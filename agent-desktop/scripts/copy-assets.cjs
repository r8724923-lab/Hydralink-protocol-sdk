const fs = require("node:fs");
const path = require("node:path");

const source = path.join(__dirname, "..", "src");
const destination = path.join(__dirname, "..", "dist", "agent-desktop", "src");
fs.mkdirSync(destination, { recursive: true });
for (const name of ["index.html", "styles.css"]) {
  fs.copyFileSync(path.join(source, name), path.join(destination, name));
}
