#!/usr/bin/env bash
set -euo pipefail

SKIP_TESTS=false
if [[ "${1:-}" == "--skip-tests" ]]; then
    SKIP_TESTS=true
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

version="$(awk '
    /<artifactId>superset-importer<\/artifactId>/ { found=1; next }
    found && /<version>/ {
        gsub(/.*<version>|<\/version>.*/, "")
        print
        exit
    }
' pom.xml)"
if [[ -z "$version" ]]; then
    echo "Could not determine project version from pom.xml" >&2
    exit 1
fi
artifact="superset-importer"
jar_name="$artifact-$version.jar"

for tool in mvn jpackage tar; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "Required tool '$tool' was not found in PATH." >&2
        exit 1
    fi
done

echo "==> Building $jar_name ..."
if [[ "$SKIP_TESTS" == "true" ]]; then
    mvn -q -DskipTests package
else
    mvn -q package
fi

jar_path="$ROOT/target/$jar_name"
if [[ ! -f "$jar_path" ]]; then
    echo "Built jar not found: $jar_path" >&2
    exit 1
fi

input_dir="$ROOT/target/jpackage-input"
dest_dir="$ROOT/target/dist"
temp_dir="$ROOT/target/jpackage-tmp"
app_dir="$dest_dir/SupersetImporter"

rm -rf "$input_dir" "$temp_dir" "$app_dir"
mkdir -p "$input_dir" "$dest_dir"
cp "$jar_path" "$input_dir/$jar_name"

# Runtime modules used by Spring Boot, Tomcat, H2, HTTPS, logging and AWT/browser integration.
modules="java.base,java.compiler,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.transaction.xa,java.xml,jdk.charsets,jdk.crypto.ec,jdk.localedata,jdk.management,jdk.naming.dns,jdk.unsupported,jdk.zipfs"

echo "==> Running jpackage ..."
jpackage \
    --type app-image \
    --name SupersetImporter \
    --app-version "$version" \
    --vendor "Superset Importer" \
    --description "Web tool for importing Superset dashboards" \
    --input "$input_dir" \
    --main-jar "$jar_name" \
    --main-class org.springframework.boot.loader.launch.JarLauncher \
    --dest "$dest_dir" \
    --temp "$temp_dir" \
    --java-options -Dimporter.portable=true \
    --java-options -Djava.awt.headless=false \
    --add-modules "$modules" \
    --jlink-options "--strip-debug --no-header-files --no-man-pages --compress=zip-6"

launcher="$app_dir/bin/SupersetImporter"
if [[ ! -x "$launcher" ]]; then
    echo "Expected launcher not found or not executable: $launcher" >&2
    exit 1
fi

printf '%s\n' "$version" > "$app_dir/VERSION"
if [[ ! -f "$ROOT/packaging/update.sh" ]]; then
    echo "Required updater file not found: $ROOT/packaging/update.sh" >&2
    exit 1
fi
cp "$ROOT/packaging/update.sh" "$app_dir/update.sh"
chmod +x "$app_dir/update.sh"

archive="$dest_dir/SupersetImporter-$version-linux-x64.tar.gz"
rm -f "$archive"
echo "==> Creating tar.gz archive ..."
tar -czf "$archive" -C "$dest_dir" SupersetImporter

echo ""
echo "Build complete:"
echo "  Folder  : $app_dir"
echo "  Launcher: $launcher"
echo "  Archive : $archive"
