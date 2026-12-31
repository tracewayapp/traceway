#!/usr/bin/env bash
# Builds the PostgreSQL and ClickHouse server as one fully static Linux binary: a server older than
# the build machine, or without libpq, runs it. Cross-builds from any Linux or macOS machine.
#
#   static-build/build.sh <x86_64|aarch64> <output file>
#
# Needs cargo, python3 with venv, perl, make, bison, flex and libclang. The C toolchain is zig,
# installed with cargo-zigbuild from requirements.txt. OpenSSL and libpq are built from the sources
# pinned here. All of it stays in STATIC_BUILD_CACHE (default: target/static-build) for the next
# build; only its "ready" folder is worth keeping between machines.
set -euo pipefail

OPENSSL=3.5.10
OPENSSL_SHA256=809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03
POSTGRES=18.7
POSTGRES_SHA256=19c2dc7d8520e10532d082b43c36c4d2dcc6cd9e40506c6f598e7338f84bbde7

fail() {
    echo "ERROR: $1" >&2
    exit 1
}

case "${1:-}" in
    x86_64) openssl_target=linux-x86_64 ;;
    aarch64) openssl_target=linux-aarch64 ;;
    *) fail "usage: build.sh <x86_64|aarch64> <output file>" ;;
esac
arch=$1
output=${2:?an output file}
[[ $output == /* ]] || output="$PWD/$output"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cache="${STATIC_BUILD_CACHE:-$here/../target/static-build}"
mkdir -p "$cache/ready" "$cache/bin"
cache="$(cd "$cache" && pwd)"
target="$arch-unknown-linux-musl"
jobs="${CARGO_BUILD_JOBS:-$(getconf _NPROCESSORS_ONLN)}"

for tool in cargo python3 perl make curl; do
    command -v "$tool" >/dev/null || fail "$tool not found"
done

checksum() {
    if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1
}

tools="$cache/tools-$(checksum "$here/requirements.txt" | cut -c1-12)"
python3 -m venv "$tools"
"$tools/bin/pip" install --quiet --disable-pip-version-check --require-hashes --only-binary :all: -r "$here/requirements.txt"
if command -v rustup >/dev/null; then
    rustup target add "$target"
fi

# The compilers under names a configure script takes, and zig under the one cargo-zigbuild does.
wrap() { # name command...
    local name=$1
    shift
    { echo '#!/bin/sh'; printf 'exec'; printf ' %q' "$@"; echo ' "$@"'; } >"$cache/bin/$name"
    chmod +x "$cache/bin/$name"
}
wrap zig "$tools/bin/python3" -m ziglang
wrap "$arch-cc" "$cache/bin/zig" cc -target "$arch-linux-musl"
wrap "$arch-ar" "$cache/bin/zig" ar
wrap "$arch-ranlib" "$cache/bin/zig" ranlib

source_of() { # url sha256: prints the folder it was unpacked to
    local archive="$cache/${1##*/}"
    [ -e "$archive" ] || curl -fsSL --retry 3 -o "$archive" "$1"
    [ "$(checksum "$archive")" = "$2" ] || fail "wrong checksum: $archive from $1"
    mkdir -p "$cache/$arch"
    tar -xzf "$archive" -C "$cache/$arch"
    echo "$cache/$arch/$(basename "$archive" .tar.gz)"
}

libraries="$cache/ready/$arch-openssl-$OPENSSL-libpq-$POSTGRES"
if [ ! -e "$libraries" ]; then
    prefix="$cache/$arch/prefix"
    log="$cache/$arch-libraries.log"
    echo "Building OpenSSL $OPENSSL and libpq $POSTGRES for $target (log: $log)"
    openssl="$(source_of "https://github.com/openssl/openssl/releases/download/openssl-$OPENSSL/openssl-$OPENSSL.tar.gz" "$OPENSSL_SHA256")"
    postgres="$(source_of "https://ftp.postgresql.org/pub/source/v$POSTGRES/postgresql-$POSTGRES.tar.gz" "$POSTGRES_SHA256")"
    export CC="$cache/bin/$arch-cc" AR="$cache/bin/$arch-ar" RANLIB="$cache/bin/$arch-ranlib"
    (
        set -e
        cd "$openssl"
        # The certificates are those of the machine it runs on. Amazon Linux, RHEL and Fedora keep
        # them under /etc/pki/tls; SSL_CERT_FILE names them on any other system.
        ./Configure "$openssl_target" no-shared no-tests no-apps no-docs no-dso no-module no-engine \
            --prefix="$prefix" --libdir=lib --openssldir=/etc/pki/tls
        make -j"$jobs" build_libs
        make install_dev

        cd "$postgres"
        CPPFLAGS="-I$prefix/include" LDFLAGS="-L$prefix/lib" ./configure --host="$arch-linux-musl" \
            --prefix="$prefix" --with-ssl=openssl --without-readline --without-zlib --without-icu
        make -j"$jobs" -C src/backend generated-headers
        make -j"$jobs" -C src/common
        make -j"$jobs" -C src/port
        make -j"$jobs" -C src/interfaces/libpq all-static-lib
        cp src/interfaces/libpq/libpq-fe.h src/interfaces/libpq/libpq-events.h src/include/postgres_ext.h "$prefix/include/"
        cp src/include/pg_config_ext.h "$prefix/include/" 2>/dev/null || true
        # One archive, since the crate that links it asks for libpq alone.
        printf 'create %s\naddlib %s\naddlib %s\naddlib %s\nsave\nend\n' "$prefix/lib/libpq.a" \
            src/interfaces/libpq/libpq.a src/common/libpgcommon_shlib.a src/port/libpgport_shlib.a | "$AR" -M
        "$RANLIB" "$prefix/lib/libpq.a"
    ) >"$log" 2>&1 || {
        tail -n 40 "$log" >&2
        fail "OpenSSL or libpq did not build"
    }
    unset CC AR RANLIB
    mv "$prefix" "$libraries"
fi

env_target="${target//-/_}"
env_upper="$(tr '[:lower:]' '[:upper:]' <<<"$env_target")"
export PATH="$tools/bin:$PATH" CARGO_ZIGBUILD_ZIG_PATH="$cache/bin/zig"
export "${env_upper}_OPENSSL_DIR=$libraries" "${env_upper}_OPENSSL_STATIC=1"
export "PQ_LIB_STATIC_$env_upper=1" PQ_LIB_DIR="$libraries/lib"
# Without it libpq-sys reads libpq's header from /usr/include, and with it the machine's libc.
printf '#!/bin/sh\n[ "$1" = --includedir ] && echo %q\n' "$libraries/include" >"$cache/bin/$arch-pg_config"
chmod +x "$cache/bin/$arch-pg_config"
export "PG_CONFIG_$env_upper=$cache/bin/$arch-pg_config"
# bindgen would read the headers of the machine it runs on.
zig_lib="$("$tools/bin/python3" -c 'import os, ziglang; print(os.path.join(os.path.dirname(ziglang.__file__), "lib"))')"
headers="-nostdinc -isystem $zig_lib/include"
for folder in "$arch-linux-musl" generic-musl "${arch/x86_64/x86}-linux-any" any-linux-any; do
    headers+=" -isystem $zig_lib/libc/include/$folder"
done
manifest="${STATIC_BUILD_MANIFEST:-$here/../Cargo.toml}"
package="${STATIC_BUILD_PACKAGE:-traceway-rust}"
bin="${STATIC_BUILD_BIN:-traceway-rust}"
features="${STATIC_BUILD_FEATURES-pgch}"
manifest_dir="$(cd "$(dirname "$manifest")" && pwd)"
cd "$manifest_dir"
feature_args=()
if [ -n "$features" ]; then
    feature_args=(--features "$features")
fi
# Optimized as one program, which takes minutes and is only worth it for what is shipped.
export CARGO_PROFILE_RELEASE_LTO=fat CARGO_PROFILE_RELEASE_CODEGEN_UNITS=1
# The dashes keep cargo-zigbuild from setting its own, which bindgen would read first.
env "BINDGEN_EXTRA_CLANG_ARGS_$target=$headers" cargo zigbuild --release --locked \
    --manifest-path "$manifest" -p "$package" --bin "$bin" "${feature_args[@]}" --target "$target"
built="${CARGO_TARGET_DIR:-$manifest_dir/target}/$target/release/$bin"
if command -v file >/dev/null; then
    file "$built" | grep -Eq 'statically linked|static-pie linked' || fail "$built is not static"
fi
install -m 755 "$built" "$output"
echo "Built $output ($target, static)"
