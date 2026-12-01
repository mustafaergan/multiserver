package com.optona.multiserver.core;

import java.nio.file.Path;
import java.nio.file.Paths;

/** Where the configuration, the instance folders and the daemon's connection file live. */
public final class Home {
    public static final String CONFIG = "servers.json";

    private Home() {
    }

    /** {@code -Dmultiserver.home}, then {@code MULTISERVER_HOME}, then {@code ~/.mydebug-multiserver}. */
    public static Path dir() {
        String p = System.getProperty("multiserver.home");
        if (p == null || p.isEmpty()) p = System.getenv("MULTISERVER_HOME");
        if (p == null || p.isEmpty()) return Paths.get(System.getProperty("user.home"), ".mydebug-multiserver");
        return Paths.get(p).toAbsolutePath().normalize();
    }

    public static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    /** A template for a first servers.json; the example entry is meant to be replaced. */
    public static String configTemplate() {
        return "{\n"
            + "  \"tomcats\": { \"default\": \"C:/tools/apache-tomcat-10.1.34\" },\n"
            + "  \"servers\": [\n"
            + "    {\n"
            + "      \"name\": \"example\",\n"
            + "      \"repo\": \"C:/dev/example\",\n"
            + "      \"build\": \"mvn -q -DskipTests package\",\n"
            + "      \"artifact\": \"target/example.war\",\n"
            + "      \"context\": \"/example\"\n"
            + "    }\n"
            + "  ],\n"
            + "  \"profiles\": {}\n"
            + "}\n";
    }
}
