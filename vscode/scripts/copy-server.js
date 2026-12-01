// Copies the server jar (daemon, MCP bridge, CLI; built by Gradle in ../core) into the extension before packaging.
const fs = require('fs');
const path = require('path');

const source = path.join(__dirname, '..', '..', 'core', 'build', 'libs', 'multiserver-server.jar');
const target = path.join(__dirname, '..', 'server', 'multiserver-server.jar');

if (!fs.existsSync(source)) {
    console.error(`Server jar not found: ${source}\nBuild it first: gradlew :core:jar`);
    process.exit(1);
}
fs.mkdirSync(path.dirname(target), { recursive: true });
fs.copyFileSync(source, target);
console.log(`copied ${path.relative(process.cwd(), source)} -> ${path.relative(process.cwd(), target)}`);
