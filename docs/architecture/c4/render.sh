#!/usr/bin/env bash
# Renders the C4 views in workspace.dsl to SVG in ./diagrams. PNG=1 ./render.sh also writes PNGs (for slides; not committed).
# Needs Docker. Edit workspace.dsl, run this, commit both: the SVGs are generated, never edited by hand.
set -euo pipefail
cd "$(dirname "$0")"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
docker run --rm -v "$PWD":/usr/local/structurizr -v "$tmp":/out structurizr/cli:2024.03.03 \
  export -workspace /usr/local/structurizr/workspace.dsl -format plantuml/c4plantuml -output /out
mkdir -p diagrams
for f in "$tmp"/structurizr-*.puml; do
  n="$(basename "$f" .puml)"; n="${n#structurizr-}"
  cp "$f" "$tmp/$n.puml"
done
rm -f "$tmp"/structurizr-*.puml
docker run --rm -v "$tmp":/data plantuml/plantuml:1.2024.7 -tsvg /data/*.puml
if [ "${PNG:-0}" = 1 ]; then docker run --rm -v "$tmp":/data plantuml/plantuml:1.2024.7 -tpng /data/*.puml; cp "$tmp"/*.png diagrams/; fi
cp "$tmp"/*.svg diagrams/
echo "rendered: $(ls diagrams | tr '\n' ' ')"
