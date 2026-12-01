package com.optona.multiserver.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Builds a private CATALINA_BASE for an instance and the command that starts it. One Tomcat installation
 * (CATALINA_HOME) serves any number of instances; nothing is written into it.
 */
final class Tomcat {
    private static final String SERVER_XML =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        + "<Server port=\"${shutdown.port}\" shutdown=\"${shutdown.key}\">\n"
        + "  <Listener className=\"org.apache.catalina.startup.VersionLoggerListener\"/>\n"
        + "  <Listener className=\"org.apache.catalina.core.JreMemoryLeakPreventionListener\"/>\n"
        + "  <Listener className=\"org.apache.catalina.core.ThreadLocalLeakPreventionListener\"/>\n"
        + "  <Service name=\"Catalina\">\n"
        + "    <Connector port=\"${http.port}\" address=\"127.0.0.1\" protocol=\"HTTP/1.1\" connectionTimeout=\"20000\"/>\n"
        + "    <Engine name=\"Catalina\" defaultHost=\"localhost\">\n"
        + "      <Host name=\"localhost\" appBase=\"webapps\" unpackWARs=\"true\" autoDeploy=\"false\"/>\n"
        + "    </Engine>\n"
        + "  </Service>\n"
        + "</Server>\n";

    private static final Pattern CONTEXT_TAG = Pattern.compile("<Context(?=[\\s/>])");

    private Tomcat() {
    }

    static void prepareBase(Path base, Path tomcatHome, Path artifact, Config.ServerDef def, Instance inst) throws IOException {
        Path conf = base.resolve("conf");
        for (String d : new String[] {"conf", "logs", "temp", "work", "webapps"}) Files.createDirectories(base.resolve(d));
        try (DirectoryStream<Path> files = Files.newDirectoryStream(tomcatHome.resolve("conf"))) {
            for (Path f : files) {
                if (Files.isRegularFile(f)) Files.copy(f, conf.resolve(f.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }

        String serverXml = SERVER_XML;
        if (def.serverXml != null) {
            Path custom = inst.workDir.resolve(def.serverXml).normalize();
            if (!Files.isRegularFile(custom)) throw new ToolException("serverXml not found: " + custom);
            serverXml = new String(Files.readAllBytes(custom), StandardCharsets.UTF_8);
            if (!serverXml.contains("${http.port}")) {
                throw new ToolException(custom + " must use ${http.port} for its connector port (and ${shutdown.port}, ${shutdown.key} on <Server>)");
            }
        }
        serverXml = serverXml
            .replace("${http.port}", String.valueOf(inst.httpPort))
            .replace("${shutdown.port}", String.valueOf(inst.shutdownPort))
            .replace("${shutdown.key}", inst.shutdownKey);
        Files.write(conf.resolve("server.xml"), serverXml.getBytes(StandardCharsets.UTF_8));

        Path contexts = conf.resolve("Catalina").resolve("localhost");
        Files.createDirectories(contexts);
        try (DirectoryStream<Path> old = Files.newDirectoryStream(contexts, "*.xml")) {
            for (Path f : old) Files.delete(f);
        }
        Files.write(contexts.resolve(contextFileName(def.context)),
            contextXml(artifact, inst.httpPort).getBytes(StandardCharsets.UTF_8));
    }

    /** "" becomes ROOT.xml, "/a/b" becomes a#b.xml; that is how Tomcat derives the path from the file name. */
    static String contextFileName(String context) {
        return (context.isEmpty() ? "ROOT" : context.substring(1).replace('/', '#')) + ".xml";
    }

    /**
     * The application's own META-INF/context.xml (Tomcat ignores it once a descriptor exists in conf) with the
     * docBase pointing at the artifact. The session cookie gets a per-port name because browsers share cookies
     * between ports of localhost, which would log one instance out whenever another is used.
     */
    static String contextXml(Path artifact, int httpPort) throws IOException {
        String xml = embeddedContext(artifact);
        Matcher m = xml == null ? null : CONTEXT_TAG.matcher(xml);
        if (m == null || !m.find()) {
            xml = "<Context/>";
            m = CONTEXT_TAG.matcher(xml);
            m.find();
        }
        int tagEnd = xml.indexOf('>', m.end());
        String attributes = xml.substring(m.end(), tagEnd)
            .replaceAll("\\s(docBase|path)\\s*=\\s*(\"[^\"]*\"|'[^']*')", "");
        String added = " docBase=\"" + escape(artifact.toString()) + "\"";
        if (!attributes.contains("sessionCookieName")) added += " sessionCookieName=\"JSESSIONID_" + httpPort + "\"";
        return xml.substring(0, m.end()) + added + attributes + xml.substring(tagEnd);
    }

    private static String embeddedContext(Path artifact) throws IOException {
        if (Files.isDirectory(artifact)) {
            Path f = artifact.resolve("META-INF").resolve("context.xml");
            return Files.isRegularFile(f) ? new String(Files.readAllBytes(f), StandardCharsets.UTF_8) : null;
        }
        try (ZipFile war = new ZipFile(artifact.toFile())) {
            ZipEntry e = war.getEntry("META-INF/context.xml");
            if (e == null) return null;
            try (InputStream in = war.getInputStream(e)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
    }

    /** Tomcat is started directly with java, not through catalina.bat/sh, so no shell ever parses the arguments. */
    static List<String> command(Path javaHome, Path tomcatHome, Path base, List<String> jvmArgs, int debugPort) {
        List<String> c = new ArrayList<>();
        c.add(javaHome.resolve("bin").resolve(Home.windows() ? "java.exe" : "java").toString());
        if (javaMajor(javaHome) >= 9) {
            for (String p : new String[] {"java.base/java.lang", "java.base/java.io", "java.base/java.util",
                "java.base/java.util.concurrent", "java.rmi/sun.rmi.transport"}) {
                c.add("--add-opens=" + p + "=ALL-UNNAMED");
            }
        }
        if (debugPort > 0) c.add("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:" + debugPort);
        c.add("-Dcatalina.home=" + tomcatHome);
        c.add("-Dcatalina.base=" + base);
        c.add("-Djava.io.tmpdir=" + base.resolve("temp"));
        c.add("-Djava.util.logging.config.file=" + base.resolve("conf").resolve("logging.properties"));
        c.add("-Djava.util.logging.manager=org.apache.juli.ClassLoaderLogManager");
        c.addAll(jvmArgs);
        c.add("-classpath");
        Path bin = tomcatHome.resolve("bin");
        c.add(bin.resolve("bootstrap.jar") + System.getProperty("path.separator") + bin.resolve("tomcat-juli.jar"));
        c.add("org.apache.catalina.startup.Bootstrap");
        c.add("start");
        return c;
    }

    /** Major version from the JDK's release file; 17 is assumed when it cannot be read. */
    static int javaMajor(Path javaHome) {
        try {
            for (String line : Files.readAllLines(javaHome.resolve("release"), StandardCharsets.UTF_8)) {
                Matcher m = Pattern.compile("JAVA_VERSION=\"?(\\d+)(?:\\.(\\d+))?").matcher(line);
                if (m.find()) {
                    int major = Integer.parseInt(m.group(1));
                    return major == 1 && m.group(2) != null ? Integer.parseInt(m.group(2)) : major;
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return 17;
    }

    /** Asks Tomcat to stop the way shutdown.bat does: the key on the shutdown port. */
    static void shutdown(int port, String key) {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port); OutputStream out = s.getOutputStream()) {
            out.write(key.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ignored) {
            // Not listening (yet, or any more); the caller falls back to ending the process.
        }
    }

    /** HTTP status of a GET, or -1 while nothing answers. Any status means the connector is serving. */
    static int probe(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(1000);
            c.setReadTimeout(3000);
            c.setInstanceFollowRedirects(false);
            return c.getResponseCode();
        } catch (IOException e) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
