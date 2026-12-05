#!/bin/sh
set -eu

ref=${1:?Usage: build-libpg-query.sh REF /absolute/output-directory}
out=${2:?Usage: build-libpg-query.sh REF /absolute/output-directory}
case "$out" in
    /*) ;;
    *) printf '%s\n' 'The output directory must be an absolute path.' >&2; exit 1 ;;
esac

mkdir -p "$out"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git clone --depth 1 --branch "$ref" https://github.com/pganalyze/libpg_query.git "$work/source"
cd "$work/source"

case "${MSYSTEM:-$(uname -s)}" in
    Darwin)
        MACOSX_DEPLOYMENT_TARGET=11.0 make -j2 build_shared CFLAGS=-std=gnu11
        cp libpg_query.dylib "$out/"
        ;;
    Linux)
        make -j2 build_shared CFLAGS=-std=gnu11 LDFLAGS="-pthread -Wl,-z,defs" LIBS=-lm
        cp libpg_query.so "$out/"
        ;;
    UCRT64|MINGW64*)
        make -j2 build CC=gcc CFLAGS=-std=gnu11
        gcc -shared -static -static-libgcc -pthread -o "$out/pg_query.dll" \
            -Wl,--export-all-symbols,--whole-archive libpg_query.a -Wl,--no-whole-archive -lws2_32
        ;;
    *)
        printf 'Unsupported build host: %s\n' "$(uname -s)" >&2
        exit 1
        ;;
esac

mkdir -p "$out/licenses"
cp LICENSE "$out/licenses/libpg_query.txt"
cp src/postgres/COPYRIGHT "$out/licenses/PostgreSQL.txt"
cp vendor/upb/LICENSE "$out/licenses/upb.txt"
# These vendored files carry their notices in the source headers.
cp vendor/xxhash/xxhash.h "$out/licenses/"
cp vendor/upb/third_party/utf8_range/utf8_range.c "$out/licenses/"
