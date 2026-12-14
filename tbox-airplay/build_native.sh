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
  build-base autoconf automake libtool pkgconf git xxd bash python3 \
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

# Add AirPlay 2 NTP timing support (activated by TBOX_AP2_NTP=1):
# - Clears SupportsPTP (bit 41) while preserving AirPlay 2 Buffered Audio (bit 40) and
#   Unified Media Control (bit 50) so iOS negotiates AP2 timingProtocol="NTP" without PTP/nqptp
# - Implements AP2 SETUP Phase 1 & Phase 2 for ntp_stream (eventPort + UDP timingPort + NTP sync)
# - Bridges rtp.c's existing UDP NTP clock offset into get_ptp_anchor_local_time_info_extended()
python3 - <<'PY'
def patch_file(path, replacements):
    with open(path, 'r', encoding='utf-8') as f:
        text = f.read()
    for idx, (old, new) in enumerate(replacements):
        count = text.count(old)
        assert count == 1, f"{path} hunk #{idx}: expected 1 match, got {count}"
        text = text.replace(old, new, 1)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)
    print(f"Patched {path} ({len(replacements)} hunks)")

# 1. player.h: track AP2 NTP timing thread lifecycle on the RTSP connection
patch_file("player.h", [
    (
        "  uint16_t local_timing_port;\n",
        "  uint16_t local_timing_port;\n"
        "  int ap2_ntp_timing_running;\n",
    ),
])

# 2. shairport.c: TBOX_AP2_NTP=1 clears SupportsPTP (bit 41) and skips NQPTP startup check
patch_file("shairport.c", [
    (
        "  // now generate the fex field\n"
        "  uint8_t fexbytes[8];\n",
        "  if (getenv(\"TBOX_AP2_NTP\") != NULL && strcmp(getenv(\"TBOX_AP2_NTP\"), \"1\") == 0) {\n"
        "    config.airplay_features &= ~((uint64_t)1 << 41); // clear SupportsPTP -> negotiate AP2 NTP\n"
        "    debug(1, \"TBOX_AP2_NTP=1: cleared SupportsPTP (bit 41), features=0x%\" PRIx64 \".\", config.airplay_features);\n"
        "  }\n"
        "\n"
        "  // now generate the fex field\n"
        "  uint8_t fexbytes[8];\n",
    ),
    (
        "  // don't bother checking for NQPTP if we are providing a classic service\n"
        "  if (config.service_type != APST_classic) {\n",
        "  // don't bother checking for NQPTP if we are providing a classic service or AP2 NTP mode\n"
        "  if (config.service_type != APST_classic && getenv(\"TBOX_AP2_NTP\") != NULL && strcmp(getenv(\"TBOX_AP2_NTP\"), \"1\") == 0) {\n"
        "    if (config.service_type == APST_auto) config.service_type = APST_airplay2;\n"
        "    debug(1, \"TBOX_AP2_NTP=1: running AirPlay 2 in NTP timing mode (NQPTP not required).\");\n"
        "  } else if (config.service_type != APST_classic) {\n",
    ),
])

# 3. rtsp.c: handle AP2 ntp_stream in SETUP Phase 1 & Phase 2, guard nqptp messages, clean up timing thread
patch_file("rtsp.c", [
    (
        "#include <openssl/evp.h>\n",
        "#include <openssl/evp.h>\n"
        "#include <openssl/hmac.h>\n",
    ),
    (
        "      networkTimeSecs = networkTimeSecs * 1000000000; // turn the whole seconds into ns\n",
        "      // In AirPlay 2 NTP mode, iOS sends uptime seconds in SETRATEANCHORTIME while UDP 0xd3\n"
        "      // timing replies add the 70-year NTP epoch offset (2208988800 s). Align the epoch.\n"
        "      if (conn->airplay_stream_category == ntp_stream && networkTimeSecs < 2208988800ULL) {\n"
        "        networkTimeSecs += 2208988800ULL;\n"
        "      }\n"
        "      networkTimeSecs = networkTimeSecs * 1000000000; // turn the whole seconds into ns\n",
    ),
    (
        "          plist_t item = plist_dict_get_item(stream0, \"shk\"); // session key\n"
        "          uint64_t item_value = 0;\n"
        "          if (item != NULL) {\n"
        "            plist_get_data_val(item, (char **)&conn->session_key,\n"
        "                               &item_value); // item_value is the session key length (?)\n",
        "          plist_t item = plist_dict_get_item(stream0, \"shk\"); // session key\n"
        "          uint64_t item_value = 0;\n"
        "          if (conn->session_key != NULL) {\n"
        "            free(conn->session_key);\n"
        "            conn->session_key = NULL;\n"
        "          }\n"
        "          if (item != NULL) {\n"
        "            plist_get_data_val(item, (char **)&conn->session_key,\n"
        "                               &item_value); // item_value is the session key length (?)\n",
    ),
    (
        "          } else {\n"
        "            warn(\"No session key (shk) property in setup! This is fatal!\");\n"
        "            // This doesn't work right now. Not sure how to proceed.\n"
        "            //debug(1, \"shared secret length is %zu.\", conn->pair_setup_result->shared_secret_len);\n"
        "            //unsigned char *zeroSessionKey = calloc(conn->pair_setup_result->shared_secret_len, 1);\n"
        "            // memcpy(zeroSessionKey, conn->pair_setup_result->shared_secret, 32);\n"
        "            //conn->session_key = zeroSessionKey;\n"
        "          }\n",
        "          } else {\n"
        "            // Under AP2 NTP, Realtime Audio (type 96) omits shk and derives its 32-byte\n"
        "            // ChaCha20-Poly1305 key via HKDF-SHA512(shared_secret, \"DataStream-Salt\" + scid,\n"
        "            // \"DataStream-Output-Encryption-Key\").\n"
        "            uint64_t scid = 0;\n"
        "            plist_t scid_item = plist_dict_get_item(stream0, \"streamConnectionID\");\n"
        "            if (scid_item != NULL) plist_get_uint_val(scid_item, &scid);\n"
        "            if (conn->pair_setup_result != NULL && conn->pair_setup_result->shared_secret_len > 0 && scid != 0) {\n"
        "              unsigned char prk[64], okm[64];\n"
        "              unsigned int prk_len = 0, okm_len = 0;\n"
        "              char salt_buf[64];\n"
        "              int salt_len = snprintf(salt_buf, sizeof(salt_buf), \"DataStream-Salt%\" PRIu64, scid);\n"
        "              const char *info_str = \"DataStream-Output-Encryption-Key\";\n"
        "              size_t info_len = strlen(info_str);\n"
        "              unsigned char info_ctr[64];\n"
        "              memcpy(info_ctr, info_str, info_len);\n"
        "              info_ctr[info_len] = 0x01;\n"
        "              if (salt_len > 0 &&\n"
        "                  HMAC(EVP_sha512(), salt_buf, salt_len,\n"
        "                       conn->pair_setup_result->shared_secret,\n"
        "                       conn->pair_setup_result->shared_secret_len,\n"
        "                       prk, &prk_len) != NULL &&\n"
        "                  HMAC(EVP_sha512(), prk, (int)prk_len,\n"
        "                       info_ctr, info_len + 1,\n"
        "                       okm, &okm_len) != NULL && okm_len >= 32) {\n"
        "                conn->session_key = malloc(32);\n"
        "                if (conn->session_key != NULL) {\n"
        "                  memcpy(conn->session_key, okm, 32);\n"
        "                  debug(1, \"Connection %d: SETUP without shk -> derived key via DataStream-Salt%\" PRIu64 \".\",\n"
        "                        conn->connection_number, scid);\n"
        "                }\n"
        "              }\n"
        "            }\n"
        "            if (conn->session_key == NULL) {\n"
        "              debug(1, \"Connection %d: SETUP without shk (unable to derive session_key).\", conn->connection_number);\n"
        "            }\n"
        "          }\n",
    ),
    (
        "        ptp_send_control_message_string(\n"
        "            \"B\"); // signify clock dependability period is \"B\"eginning (or resuming)\n",
        "        if (conn->airplay_stream_category == ptp_stream)\n"
        "          ptp_send_control_message_string(\n"
        "              \"B\"); // signify clock dependability period is \"B\"eginning (or resuming)\n",
    ),
    (
        "        ptp_send_control_message_string(\"P\"); // signify play is \"P\"ausing\n",
        "        if (conn->airplay_stream_category == ptp_stream)\n"
        "          ptp_send_control_message_string(\"P\"); // signify play is \"P\"ausing\n",
    ),
    (
        "            conn->airplay_stream_category = ntp_stream;\n"
        "            conn->timing_type = ts_ntp;\n"
        "            do_pthread_setname(&conn->thread, \"ap2_ntp_%d\", conn->connection_number);\n",
        "            conn->airplay_stream_category = ntp_stream;\n"
        "            // Keep ts_ptp so player.c and rtp.c use the AP2 anchor pipeline; rtp.c\n"
        "            // checks airplay_stream_category == ntp_stream to supply the NTP clock offset.\n"
        "            conn->timing_type = ts_ptp;\n"
        "            do_pthread_setname(&conn->thread, \"ap2_ntp_%d\", conn->connection_number);\n",
    ),
    (
        "          if (conn->airplay_stream_category == ptp_stream) {\n",
        "          if (conn->airplay_stream_category == ptp_stream || conn->airplay_stream_category == ntp_stream) {\n",
    ),
    (
        "              plist_dict_set_item(setupResponsePlist, \"timingPort\", plist_new_uint(0)); // dummy\n"
        "  \n"
        "              // Make up the timing peer info list part of the response...\n",
        "              if (conn->airplay_stream_category == ntp_stream) {\n"
        "                uint64_t client_tport = 0;\n"
        "                plist_t tp_item = plist_dict_get_item(messagePlist, \"timingPort\");\n"
        "                if (tp_item != NULL) plist_get_uint_val(tp_item, &client_tport);\n"
        "                memset(&conn->rtp_client_timing_socket, 0, sizeof(conn->rtp_client_timing_socket));\n"
        "                if (client_tport > 0) {\n"
        "                  struct addrinfo thints, *tservinfo = NULL;\n"
        "                  memset(&thints, 0, sizeof(thints));\n"
        "                  thints.ai_family = conn->connection_ip_family;\n"
        "                  thints.ai_socktype = SOCK_DGRAM;\n"
        "                  char tportstr[20];\n"
        "                  snprintf(tportstr, sizeof(tportstr), \"%\" PRIu64, client_tport);\n"
        "                  if (getaddrinfo(conn->client_ip_string, tportstr, &thints, &tservinfo) == 0 && tservinfo != NULL) {\n"
        "#ifdef AF_INET6\n"
        "                    if (tservinfo->ai_family == AF_INET6) {\n"
        "                      memcpy(&conn->rtp_client_timing_socket, tservinfo->ai_addr, sizeof(struct sockaddr_in6));\n"
        "                      ((struct sockaddr_in6 *)&conn->rtp_client_timing_socket)->sin6_scope_id = conn->self_scope_id;\n"
        "                    } else\n"
        "#endif\n"
        "                      memcpy(&conn->rtp_client_timing_socket, tservinfo->ai_addr, sizeof(struct sockaddr_in));\n"
        "                    freeaddrinfo(tservinfo);\n"
        "                  }\n"
        "                }\n"
        "                conn->local_timing_port = 0;\n"
        "                int terr = bind_socket_and_port(SOCK_DGRAM, conn->connection_ip_family,\n"
        "                                                conn->self_ip_string, conn->self_scope_id,\n"
        "                                                &conn->local_timing_port, &conn->timing_socket);\n"
        "                if (terr) {\n"
        "                  die(\"SETUP on Connection %d: Error %d: could not bind UDP NTP timing port\",\n"
        "                      conn->connection_number, terr);\n"
        "                }\n"
        "                conn->udp_clock_is_initialised = 0;\n"
        "                conn->udp_clock_sender_is_initialised = 0;\n"
        "                conn->time_ping_count = 0;\n"
        "                if (!conn->ap2_ntp_timing_running) {\n"
        "                  named_pthread_create(&conn->rtp_timing_thread, NULL, &rtp_timing_receiver,\n"
        "                                       (void *)conn, \"ap2_ntp_tim_%d\", conn->connection_number);\n"
        "                  conn->ap2_ntp_timing_running = 1;\n"
        "                }\n"
        "                debug(1, \"Connection %d: AP2 NTP UDP timing port opened: local=%u client=%\" PRIu64 \".\",\n"
        "                      conn->connection_number, conn->local_timing_port, client_tport);\n"
        "                plist_dict_set_item(setupResponsePlist, \"timingPort\",\n"
        "                                    plist_new_uint(conn->local_timing_port));\n"
        "                resp->respcode = 200;\n"
        "              } else {\n"
        "              plist_dict_set_item(setupResponsePlist, \"timingPort\", plist_new_uint(0)); // dummy\n"
        "\n"
        "              // Make up the timing peer info list part of the response...\n",
    ),
    (
        "              } else {\n"
        "                debug(1, \"SETUP on Connection %d: PTP setup -- no timingPeerInfo plist.\",\n"
        "                      conn->connection_number);\n"
        "              }\n"
        "              resp->respcode = 200;\n"
        "            }\n"
        "          } else if (conn->airplay_stream_category == ntp_stream) {\n",
        "              } else {\n"
        "                debug(1, \"SETUP on Connection %d: PTP setup -- no timingPeerInfo plist.\",\n"
        "                      conn->connection_number);\n"
        "              }\n"
        "              resp->respcode = 200;\n"
        "              }\n"
        "            }\n"
        "          } else if (conn->airplay_stream_category == ntp_stream) {\n",
    ),
    (
        "      if (conn->airplay_stream_category == ptp_stream) {\n",
        "      if (conn->airplay_stream_category == ptp_stream || conn->airplay_stream_category == ntp_stream) {\n",
    ),
    (
        "          if (ptp_shm_interface_open() !=\n"
        "              0) // it should be open already, but just in case it isn't...\n"
        "            die(\"Can not access the NQPTP service. Has it stopped running?\");\n"
        "  \n"
        "          set_client_as_ptp_clock(conn);\n"
        "          ptp_send_control_message_string(\n"
        "              \"B\"); // signify clock dependability period is \"B\"eginning (or continuing)\n",
        "          if (conn->airplay_stream_category == ptp_stream) {\n"
        "            if (ptp_shm_interface_open() !=\n"
        "                0) // it should be open already, but just in case it isn't...\n"
        "              die(\"Can not access the NQPTP service. Has it stopped running?\");\n"
        "            set_client_as_ptp_clock(conn);\n"
        "            ptp_send_control_message_string(\n"
        "                \"B\"); // signify clock dependability period is \"B\"eginning (or continuing)\n"
        "          }\n",
    ),
    (
        "    if (conn->timing_socket) {\n",
        "#ifdef CONFIG_AIRPLAY_2\n"
        "    if (conn->ap2_ntp_timing_running) {\n"
        "      pthread_cancel(conn->rtp_timing_thread);\n"
        "      pthread_join(conn->rtp_timing_thread, NULL);\n"
        "      conn->ap2_ntp_timing_running = 0;\n"
        "    }\n"
        "#endif\n"
        "    if (conn->timing_socket) {\n",
    ),
])

# 4. rtp.c: bidirectional UDP NTP responder/client + feed NTP offset into AP2 anchor clock
patch_file("rtp.c", [
    (
        "    if (!conn->rtp_running)\n"
        "      debug(1, \"rtp_timing_sender called without active stream in RTSP conversation thread %d!\",\n"
        "            conn->connection_number);\n",
        "    if (!conn->rtp_running && !conn->ap2_ntp_timing_running)\n"
        "      debug(1, \"rtp_timing_sender called without active stream in RTSP conversation thread %d!\",\n"
        "            conn->connection_number);\n",
    ),
    (
        "    conn->departure_time = get_absolute_time_in_ns();\n"
        "    socklen_t msgsize = sizeof(struct sockaddr_in);\n"
        "#ifdef AF_INET6\n"
        "    if (conn->rtp_client_timing_socket.SAFAMILY == AF_INET6) {\n"
        "      msgsize = sizeof(struct sockaddr_in6);\n"
        "    }\n"
        "#endif\n"
        "    if ((config.diagnostic_drop_packet_fraction == 0.0) ||\n"
        "        (drand48() > config.diagnostic_drop_packet_fraction)) {\n"
        "      if (sendto(conn->timing_socket, &req, sizeof(req), 0,\n"
        "                 (struct sockaddr *)&conn->rtp_client_timing_socket, msgsize) == -1) {\n",
        "    if (conn->rtp_client_timing_socket.SAFAMILY != 0) {\n"
        "    conn->departure_time = get_absolute_time_in_ns();\n"
        "    socklen_t msgsize = sizeof(struct sockaddr_in);\n"
        "#ifdef AF_INET6\n"
        "    if (conn->rtp_client_timing_socket.SAFAMILY == AF_INET6) {\n"
        "      msgsize = sizeof(struct sockaddr_in6);\n"
        "    }\n"
        "#endif\n"
        "    if ((config.diagnostic_drop_packet_fraction == 0.0) ||\n"
        "        (drand48() > config.diagnostic_drop_packet_fraction)) {\n"
        "      if (sendto(conn->timing_socket, &req, sizeof(req), 0,\n"
        "                 (struct sockaddr *)&conn->rtp_client_timing_socket, msgsize) == -1) {\n",
    ),
    (
        "    } else {\n"
        "      debug(3, \"Timing Sender Thread -- dropping outgoing packet to simulate bad network.\");\n"
        "    }\n"
        "\n"
        "    request_number++;\n",
        "    } else {\n"
        "      debug(3, \"Timing Sender Thread -- dropping outgoing packet to simulate bad network.\");\n"
        "    }\n"
        "    }\n"
        "\n"
        "    request_number++;\n",
    ),
    (
        "    nread = recv(conn->timing_socket, packet, sizeof(packet), 0);\n",
        "    SOCKADDR ntp_peer_addr;\n"
        "    socklen_t ntp_peer_len = sizeof(ntp_peer_addr);\n"
        "    memset(&ntp_peer_addr, 0, sizeof(ntp_peer_addr));\n"
        "    nread = recvfrom(conn->timing_socket, packet, sizeof(packet), 0,\n"
        "                     (struct sockaddr *)&ntp_peer_addr, &ntp_peer_len);\n",
    ),
    (
        "        } else {\n"
        "          debug(1, \"Timing port -- Unknown RTP packet of type 0x%02X length %zd.\", packet[1],\n"
        "                nread);\n"
        "        }\n",
        "        } else if (packet[1] == 0xd2 && nread >= 32) {\n"
        "          // Incoming AirPlay NTP timing request from client -> reply with 0x80 0xd3\n"
        "          if (conn->rtp_client_timing_socket.SAFAMILY == 0 && ntp_peer_len <= sizeof(conn->rtp_client_timing_socket)) {\n"
        "            memcpy(&conn->rtp_client_timing_socket, &ntp_peer_addr, ntp_peer_len);\n"
        "          }\n"
        "          uint8_t reply[32];\n"
        "          memset(reply, 0, sizeof(reply));\n"
        "          reply[0] = 0x80;\n"
        "          reply[1] = 0xd3;\n"
        "          reply[2] = packet[2];\n"
        "          reply[3] = packet[3];\n"
        "          memcpy(&reply[8], &packet[24], 8); // originate = client transmit\n"
        "          uint64_t r_sec = arrival_time / 1000000000ULL;\n"
        "          uint64_t r_frac = ((arrival_time % 1000000000ULL) << 32) / 1000000000ULL;\n"
        "          uint32_t r_sec_be = htonl((uint32_t)r_sec);\n"
        "          uint32_t r_frac_be = htonl((uint32_t)r_frac);\n"
        "          memcpy(&reply[16], &r_sec_be, 4);\n"
        "          memcpy(&reply[20], &r_frac_be, 4);\n"
        "          uint64_t t_now = get_absolute_time_in_ns();\n"
        "          uint64_t t_sec = t_now / 1000000000ULL;\n"
        "          uint64_t t_frac = ((t_now % 1000000000ULL) << 32) / 1000000000ULL;\n"
        "          uint32_t t_sec_be = htonl((uint32_t)t_sec);\n"
        "          uint32_t t_frac_be = htonl((uint32_t)t_frac);\n"
        "          memcpy(&reply[24], &t_sec_be, 4);\n"
        "          memcpy(&reply[28], &t_frac_be, 4);\n"
        "          sendto(conn->timing_socket, reply, sizeof(reply), 0,\n"
        "                 (struct sockaddr *)&ntp_peer_addr, ntp_peer_len);\n"
        "        } else {\n"
        "          debug(1, \"Timing port -- Unknown RTP packet of type 0x%02X length %zd.\", packet[1],\n"
        "                nread);\n"
        "        }\n",
    ),
    (
        "    ptp_get_clock_info(&master_clock_id, NULL, NULL, NULL, NULL);\n",
        "    if (conn->airplay_stream_category == ptp_stream)\n"
        "      ptp_get_clock_info(&master_clock_id, NULL, NULL, NULL, NULL);\n",
    ),
    (
        "    response = ptp_get_clock_info(&actual_clock_id, &actual_time_of_sample, &actual_offset, &clock_change_offset,\n"
        "                                  &start_of_mastership);\n",
        "    if (conn->airplay_stream_category == ntp_stream) {\n"
        "      if (conn->udp_clock_is_initialised != 0 && conn->time_ping_count > 0) {\n"
        "        uint64_t t_now = get_absolute_time_in_ns();\n"
        "        int64_t elapsed = (int64_t)(t_now - conn->local_to_remote_time_difference_measurement_time);\n"
        "        int64_t drift_adj = (int64_t)((conn->local_to_remote_time_gradient - 1.0) * (double)elapsed);\n"
        "        actual_offset = conn->local_to_remote_time_difference + (uint64_t)drift_adj;\n"
        "        actual_clock_id = conn->anchor_clock;\n"
        "        actual_time_of_sample = conn->local_to_remote_time_difference_measurement_time;\n"
        "        start_of_mastership = 0;\n"
        "        clock_change_offset = 0;\n"
        "        response = clock_ok;\n"
        "      } else {\n"
        "        response = clock_not_ready;\n"
        "      }\n"
        "    } else {\n"
        "      response = ptp_get_clock_info(&actual_clock_id, &actual_time_of_sample, &actual_offset, &clock_change_offset,\n"
        "                                    &start_of_mastership);\n"
        "    }\n",
    ),
    (
        "      if (response != 0) {\n"
        "        debug(3, \"Error decrypting an audio packet.\");\n"
        "      }\n"
        "      // now pass it in to the regular processing chain\n"
        "\n"
        "      unsigned long long max_int = INT_MAX; // put in the right format\n"
        "      if (new_payload_length > max_int)\n"
        "        debug(1, \"Madly long payload length!\");\n"
        "      int plen = new_payload_length; //\n"
        "      // debug(1,\"                                                        Write packet to buffer %d,\n"
        "      // timestamp %u.\", sequence_number, timestamp);\n"
        "      player_put_packet(ALAC_44100_S16_2, sequence_number, timestamp, m, plen, 0, 0,\n"
        "                        conn, sequence_number); // 0 = no mute, 0 = non discontinuous\n",
        "      if (response != 0) {\n"
        "        debug(3, \"Error decrypting an audio packet.\");\n"
        "      } else {\n"
        "        unsigned long long max_int = INT_MAX;\n"
        "        if (new_payload_length > max_int)\n"
        "          debug(1, \"Madly long payload length!\");\n"
        "        int plen = new_payload_length;\n"
        "        player_put_packet(ALAC_44100_S16_2, sequence_number, timestamp, m, plen, 0, 0,\n"
        "                          conn, sequence_number);\n"
        "      }\n",
    ),
    (
        "    if (conn->udp_clock_is_initialised == 0) {\n"
        "      packet_number = 0;\n"
        "      conn->udp_clock_is_initialised = 1;\n"
        "      debug(2, \"AP2 Realtime Clock receiver initialised.\");\n"
        "    }\n",
        "    if (conn->airplay_stream_category != ntp_stream && conn->udp_clock_is_initialised == 0) {\n"
        "      packet_number = 0;\n"
        "      conn->udp_clock_is_initialised = 1;\n"
        "      debug(2, \"AP2 Realtime Clock receiver initialised.\");\n"
        "    }\n",
    ),
    (
        "    if (nread >= 28) { // must have at least 28 bytes for the timing information\n",
        "    if (nread >= 20) { // 20 bytes for AP2 NTP sync (0xd4), 28 bytes for PTP sync (0xd7)\n",
    ),
    (
        "            case 215: // code 215, effectively an anchoring announcement\n"
        "            {\n",
        "            case 0xd4: // 20-byte AirPlay 2 NTP sync packet\n"
        "            {\n"
        "              uint32_t frame_1 = nctohl(packet + 4);\n"
        "              uint64_t ps = nctohl(packet + 8);\n"
        "              uint64_t pn = nctohl(packet + 12);\n"
        "              uint64_t remote_packet_time_ns = ps * 1000000000ULL + ((pn * 1000000000ULL) >> 32);\n"
        "              uint32_t frame_2 = nctohl(packet + 16);\n"
        "              int32_t stream_specified_latency = frame_2 - frame_1;\n"
        "              int32_t net_source_latency = stream_specified_latency + ap2_realttime_stream_latency_fudge_factor;\n"
        "              net_source_latency -= (int32_t)(config.audio_backend_buffer_desired_length * conn->input_rate);\n"
        "              int32_t net_latency = net_source_latency + (int32_t)(config.audio_backend_latency_offset * conn->input_rate);\n"
        "              if (net_latency <= 0) net_latency = net_source_latency;\n"
        "              conn->latency = net_latency;\n"
        "              set_ptp_anchor_info(conn, 0, frame_1 - ap2_realttime_stream_latency_fudge_factor,\n"
        "                                  remote_packet_time_ns);\n"
        "            } break;\n"
        "            case 215: // code 215, effectively an anchoring announcement\n"
        "            if (nread >= 28) {\n",
    ),
])

# 5. player.c: guard nqptp stop message for ntp_stream
patch_file("player.c", [
    (
        "  ptp_send_control_message_string(\"E\");\n",
        "  if (conn->airplay_stream_category == ptp_stream)\n"
        "    ptp_send_control_message_string(\"E\");\n",
    ),
])

# 6. remote/remote.c: iOS omits groupUUID in AP2 NTP SETUP (leaving conn->airplay_gid == NULL);
#    fall back to config.airplay_pi so remote commands (next/prev/play/pause) never NULL-deref.
patch_file("remote/remote.c", [
    (
        "  plist_dict_set_item(params_plist, \"kMRMediaRemoteOptionDestinationDeviceUIDs\",\n"
        "                      destinationArchive(deviceUUID));\n",
        "  const char *effectiveUUID = (deviceUUID != NULL && deviceUUID[0] != 0) ? deviceUUID : config.airplay_pi;\n"
        "  if (effectiveUUID != NULL && effectiveUUID[0] != 0) {\n"
        "    plist_dict_set_item(params_plist, \"kMRMediaRemoteOptionDestinationDeviceUIDs\",\n"
        "                        destinationArchive(effectiveUUID));\n"
        "  }\n",
    ),
])
PY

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
