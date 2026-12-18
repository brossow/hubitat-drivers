#!/bin/sh
# Prints the path to the Groovy 2.4.21 jar (the line the hub runs), fetching it
# once into ~/.cache and verifying its checksum. Shared by tools/check-syntax.sh
# and the driver test runners; needs only curl and shasum.
set -eu
GROOVY_VERSION=2.4.21
GROOVY_SHA1=8e4f4c30dbb9123fbf703f256cd721bbac5c902a
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/hubitat-groovy"
JAR="$CACHE/groovy-all-$GROOVY_VERSION.jar"

if [ ! -f "$JAR" ]; then
    mkdir -p "$CACHE"
    # Maven Central now and then answers with errors for a while. Retry it, then
    # try Google's mirror of it; the checksum makes any copy safe to use.
    JAR_PATH="org/codehaus/groovy/groovy-all/$GROOVY_VERSION/groovy-all-$GROOVY_VERSION.jar"
    ok=
    for base in https://repo1.maven.org/maven2 https://maven-central.storage-download.googleapis.com/maven2; do
        if curl -sfL --retry 3 --retry-delay 5 --retry-all-errors -o "$JAR.tmp" "$base/$JAR_PATH"; then ok=1; break; fi
        echo "groovy-jar.sh: download from $base failed" >&2
    done
    [ -n "$ok" ] || { echo "groovy-jar.sh: couldn't download Groovy $GROOVY_VERSION" >&2; exit 1; }
    echo "$GROOVY_SHA1  $JAR.tmp" | shasum -a 1 -c - >/dev/null
    mv "$JAR.tmp" "$JAR"
fi
echo "$JAR"
