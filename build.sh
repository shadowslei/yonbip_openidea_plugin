#!/usr/bin/env bash
# Builds the Java helper, then the OpenIDEA plugin (which embeds the helper jar).
#   ./build.sh            build + check
#   ./build.sh pack KEY   also sign and package dist/*.oiplugin with KEY (openidea-plugin keygen KEY)
# Needs: JDK 9+ (javac --release 8), Rust with the wasm32-wasip2 target, and
#   cargo install --locked --git https://github.com/l0ng-ai/openidea --tag v0.1.56 ide-host --bin openidea-plugin
set -euo pipefail
key="${2:-}"
[[ -n "$key" && -f "$key" ]] && key="$(cd "$(dirname "$key")" && pwd)/$(basename "$key")"
cd "$(dirname "$0")"

echo "==> helper"
rm -rf helper/build
mkdir -p helper/build/classes
javac --release 8 -encoding UTF-8 -Xlint:-options -d helper/build/classes helper/src/nccstudio/*.java
printf 'Main-Class: nccstudio.Main\n' > helper/build/manifest.txt
jar cfm helper/build/nccstudio-helper.jar helper/build/manifest.txt -C helper/build/classes .
java -jar helper/build/nccstudio-helper.jar version
mkdir -p helper/build/test
javac --release 8 -encoding UTF-8 -Xlint:-options -cp helper/build/classes -d helper/build/test helper/test/nccstudio/*.java
java -cp helper/build/classes:helper/build/test nccstudio.ClasspathTest
java -cp helper/build/classes:helper/build/test nccstudio.PatchTest
java -cp helper/build/classes:helper/build/test nccstudio.SourceEncodingsTest
java -cp helper/build/classes:helper/build/test nccstudio.GbkConverterTest
java -cp helper/build/classes:helper/build/test nccstudio.ApiCacheTest
java -cp helper/build/classes:helper/build/test nccstudio.SafeFilesTest
java -cp helper/build/classes:helper/build/test nccstudio.DatasourcesTest

echo "==> plugin"
cd plugin
cargo test --quiet
openidea-plugin build

if [[ "${1:-}" == "pack" ]]; then
  [[ -f "$key" ]] || { echo "usage: ./build.sh pack <key file>" >&2; exit 2; }
  mkdir -p ../dist
  version=$(sed -n 's/^version = "\(.*\)"/\1/p' plugin.toml | head -1)
  openidea-plugin pack . --key "$key" --publisher nccstudio --out "../dist/nccstudio.yonbuilder-premium-$version.oiplugin"
  ls -la ../dist
fi
