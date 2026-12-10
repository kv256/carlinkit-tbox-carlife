#!/bin/sh
set -eu

WORK=/work
SRC=$WORK/src
TB=$WORK/tarballs
PREFIX=$WORK/alpine_prefix
OUT=$WORK/out
JOBS=$(nproc)

mkdir -p "$PREFIX/include" "$PREFIX/lib/pkgconfig" "$OUT"

echo "=== [1/5] Installing Alpine arm64 static build packages ==="
apk add --no-cache \
  build-base autoconf automake libtool pkgconf git xxd bash \
  openssl-dev openssl-libs-static \
  libconfig-dev libconfig-static \
  popt-dev popt-static \
  libplist-dev libplist-static libplist-util \
  libsodium-dev libsodium-static \
  libgcrypt-dev libgcrypt-static \
  libgpg-error-dev libgpg-error-static \
  util-linux-dev util-linux-static \
  soxr-dev soxr-static \
  zlib-dev zlib-static \
  linux-headers

export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig:/usr/lib/pkgconfig"
export CFLAGS="-O2 -march=armv8-a -I$PREFIX/include"
export LDFLAGS="-L$PREFIX/lib"

echo "=== [2/5] Building static Android-9 libdns_sd.a (/dev/socket/mdnsd) ==="
if [ ! -f "$PREFIX/lib/libdns_sd.a" ]; then
  cd "$SRC/mdnssd_stub"
  MDNS_FLAGS='-O2 -march=armv8-a -DMDNS_UDS_SERVERPATH="/dev/socket/mdnsd" -DNOT_HAVE_SA_LEN -D_GNU_SOURCE'
  cc $MDNS_FLAGS -c dnssd_clientstub.c -o dnssd_clientstub.o
  cc $MDNS_FLAGS -c dnssd_ipc.c -o dnssd_ipc.o
  cc $MDNS_FLAGS -c dnssd_clientlib.c -o dnssd_clientlib.o
  ar rcs "$PREFIX/lib/libdns_sd.a" dnssd_clientstub.o dnssd_ipc.o dnssd_clientlib.o
  cp dns_sd.h "$PREFIX/include/dns_sd.h"
fi

echo "=== [3/5] Building minimal static FFmpeg 7.1 (AAC + ALAC + swresample) ==="
if [ ! -f "$PREFIX/lib/libavcodec.a" ]; then
  rm -rf "$SRC/ffmpeg-7.1-alpine"
  mkdir -p "$SRC/ffmpeg-7.1-alpine"
  tar -xJf "$TB/ffmpeg-7.1.tar.xz" -C "$SRC/ffmpeg-7.1-alpine" --strip-components=1
  cd "$SRC/ffmpeg-7.1-alpine"
  ./configure \
    --prefix="$PREFIX" --disable-shared --enable-static \
    --disable-programs --disable-doc --disable-network --disable-debug \
    --disable-everything --disable-iconv --disable-bzlib --disable-lzma --disable-zlib \
    --enable-decoder=aac,aac_latm,alac,pcm_s16le,pcm_s16be \
    --enable-demuxer=aac,mov \
    --enable-parser=aac,aac_latm \
    --enable-swresample --enable-avformat --enable-avcodec --enable-avutil
  make -j"$JOBS"
  make install
fi

echo "=== [4/5] Patching and building static nqptp ==="
rm -rf "$SRC/nqptp-alpine"
cp -a "$SRC/nqptp" "$SRC/nqptp-alpine"
cd "$SRC/nqptp-alpine"

# Add Android SHM helper (maps "/nqptp-..." to "$TBOX_SHM_DIR/nqptp-..." since Android lacks /dev/shm)
cat > android_shm.h <<'EOF'
#ifndef ANDROID_SHM_H
#define ANDROID_SHM_H
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>
static inline int tbox_shm_open(const char *name, int oflag, mode_t mode) {
  const char *dir = getenv("TBOX_SHM_DIR");
  if (!dir || !dir[0]) dir = "/data/local/tmp";
  while (*name == '/') name++;
  char path[512];
  snprintf(path, sizeof(path), "%s/%s", dir, name);
  int fd = open(path, oflag, mode);
  if (fd >= 0 && (oflag & O_CREAT)) chmod(path, 0666);
  return fd;
}
static inline int tbox_shm_unlink(const char *name) {
  const char *dir = getenv("TBOX_SHM_DIR");
  if (!dir || !dir[0]) dir = "/data/local/tmp";
  while (*name == '/') name++;
  char path[512];
  snprintf(path, sizeof(path), "%s/%s", dir, name);
  return unlink(path);
}
#endif
EOF

sed -i '1i #include "android_shm.h"' nqptp-clock-sources.c
sed -i 's/shm_open(/tbox_shm_open(/g' nqptp-clock-sources.c
sed -i 's/shm_unlink(/tbox_shm_unlink(/g' nqptp-clock-sources.c
sed -i 's/MAP_LOCKED | MAP_SHARED/MAP_SHARED/g' nqptp-clock-sources.c

autoreconf -fi
./configure
make -j"$JOBS" LDFLAGS="-static"
strip nqptp
cp nqptp "$OUT/nqptp"

echo "=== [5/5] Patching and building static shairport-sync (AirPlay 2) ==="
rm -rf "$SRC/shairport-sync-alpine"
cp -a "$SRC/shairport-sync" "$SRC/shairport-sync-alpine"
cd "$SRC/shairport-sync-alpine"
cp "$SRC/nqptp-alpine/android_shm.h" .

sed -i '1i #include "android_shm.h"' ptp-utilities.c
sed -i 's/shm_open(/tbox_shm_open(/g' ptp-utilities.c

# Add lightweight stdin remote control loop (reads play/pause/playpause/next/prev lines from stdin)
python3 - <<'PY' || true
PY
awk '
/named_pthread_create\(&rtsp_listener_thread/ {
  print "  /* TBOX stdin remote control bridge */"
  print "  if (getenv(\"TBOX_STDIN_REMOTE\") != NULL) {"
  print "    pthread_t tbox_rc_thr;"
  print "    extern void *tbox_stdin_remote_thread(void *arg);"
  print "    pthread_create(&tbox_rc_thr, NULL, tbox_stdin_remote_thread, NULL);"
  print "    pthread_detach(tbox_rc_thr);"
  print "  }"
}
{ print }
' shairport.c > shairport.c.new && mv shairport.c.new shairport.c

cat >> remote/remote.c <<'EOF'

#include <stdio.h>
#include <string.h>
void *tbox_stdin_remote_thread(void *arg) {
  (void)arg;
  char line[128];
  while (fgets(line, sizeof(line), stdin) != NULL) {
    char *p = line;
    while (*p == ' ' || *p == '\t') p++;
    size_t len = strlen(p);
    while (len > 0 && (p[len - 1] == '\n' || p[len - 1] == '\r' || p[len - 1] == ' ')) {
      p[--len] = '\0';
    }
    if (len == 0) continue;
    if (strcmp(p, "play") == 0) remote_simple_command(rcsc_play);
    else if (strcmp(p, "pause") == 0) remote_simple_command(rcsc_pause);
    else if (strcmp(p, "playpause") == 0) remote_simple_command(rcsc_play_pause);
    else if (strcmp(p, "stop") == 0) remote_simple_command(rcsc_stop);
    else if (strcmp(p, "next") == 0 || strcmp(p, "nextitem") == 0) remote_simple_command(rcsc_next_item);
    else if (strcmp(p, "prev") == 0 || strcmp(p, "previtem") == 0) remote_simple_command(rcsc_previous_item);
    else if (strcmp(p, "disconnect") == 0) remote_simple_command(rcsc_disconnect);
  }
  return NULL;
}
EOF

sed -i 's/AM_CONDITIONAL(\[USE_REMOTE_CONTROL\].*/AM_CONDITIONAL([USE_REMOTE_CONTROL], [true])/' configure.ac

# Fix upstream shairport-sync 5.8 regression: allow Phase 2 SETUP again after stream TEARDOWN
# or stream type switch (e.g. YouTube Music Buffered Audio <-> YouTube Realtime Audio on same AP2 conn)
sed -i 's/if (conn->connection_state == connection_phase_one_setup_done)/if (conn->connection_state == connection_phase_one_setup_done || conn->connection_state == connection_phase_two_setup_done)/' rtsp.c
awk '
/if \(conn->connection_state == connection_phase_one_setup_done \|\| conn->connection_state == connection_phase_two_setup_done\)/ {
  print
  getline; print
  print "        if (conn->player_thread) {"
  print "          debug(1, \"stopping a running player during setup phase 2\");"
  print "          player_stop(conn);"
  print "          activity_monitor_signify_activity(0);"
  print "        }"
  next
}
/player_stop\(conn\); \/\/ this nulls the player_thread and cancels the threads\.\.\./ {
  print
  getline; print
  print "        if (conn->connection_state == connection_phase_two_setup_done) conn->connection_state = connection_phase_one_setup_done;"
  next
}
{ print }
' rtsp.c > rtsp.c.new && mv rtsp.c.new rtsp.c

# Emit AirPlay 2 elapsed playback time ('ssnc'/'elap', uint32 ms big-endian) alongside duration ('core'/'astm')
awk '
/metadata_store\.npi\.elapsedTimeOnReceiptOfNowPlayingInfo\.valid = 1;/ {
  print
  print "#ifdef CONFIG_METADATA_PIPE"
  print "                      {"
  print "                        int64_t pipe_elapsed_ns = elapsedTime;"
  print "                        if (playback_rate <= 0.0 && elapsed_time_item != NULL) {"
  print "                          double er = 0.0;"
  print "                          plist_get_real_val(elapsed_time_item, &er);"
  print "                          pipe_elapsed_ns = (er >= 0.0) ? (int64_t)(er * 1E9) : 0;"
  print "                        }"
  print "                        if (pipe_elapsed_ns < 0) pipe_elapsed_ns = 0;"
  print "                        uint32_t elap_ms = htonl((uint32_t)(pipe_elapsed_ns / 1000000LL));"
  print "                        send_metadata_to_pipe_queue(\x27ssnc\x27, \x27elap\x27, (const char *)&elap_ms, sizeof(elap_ms), NULL, 0);"
  print "                      }"
  print "#endif"
  next
}
{ print }
' metadata/metadata_hub_handle_command_plist.c > metadata/metadata_hub_handle_command_plist.c.new && mv metadata/metadata_hub_handle_command_plist.c.new metadata/metadata_hub_handle_command_plist.c

SOXR_OPT="--with-soxr"
SOXR_LIBS=""
if [ -f /usr/lib/libgomp.a ]; then
  SOXR_LIBS="-lgomp"
else
  # Alpine libsoxr.a references GOMP symbols; if static libgomp.a is unavailable, use built-in interpolator
  SOXR_OPT=""
fi

autoreconf -fi
./configure \
  --with-airplay-2 \
  --with-stdout \
  --with-metadata \
  --with-ssl=openssl \
  --with-dns_sd \
  $SOXR_OPT \
  --without-configfiles \
  CFLAGS="-O2 -march=armv8-a -I$PREFIX/include" \
  LDFLAGS="-L$PREFIX/lib" \
  LIBS="-ldns_sd -lgcrypt -lgpg-error -luuid $SOXR_LIBS -lz -lm -lpthread"

# Final static link with all static libs
make -j"$JOBS" LDFLAGS="-static -L$PREFIX/lib"
strip shairport-sync
cp shairport-sync "$OUT/shairport-sync"

echo "=== VERIFY STATIC BINARIES ==="
ls -lh "$OUT/nqptp" "$OUT/shairport-sync"
file "$OUT/nqptp" "$OUT/shairport-sync" 2>/dev/null || true
ldd "$OUT/nqptp" 2>&1 || true
ldd "$OUT/shairport-sync" 2>&1 || true
