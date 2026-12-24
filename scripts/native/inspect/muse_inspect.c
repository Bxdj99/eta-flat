/*
 * muse_inspect.c -- Muse Agent v1.2 native ART live-heap inspector.
 *
 * Independent implementation.  Protocol: one JSON request on stdin, one
 * JSON response on stdout.  See README.md in this directory for the full
 * contract (modes, profile, refs, limits, calibration probe).
 *
 * Design notes
 * ------------
 * - Read-only: process_vm_readv(2) first, pread(/proc/<pid>/mem) fallback.
 *   The target is never stopped, attached to, or written.
 * - Compressed references are 32-bit absolute addresses in the low 4 GiB;
 *   native pointers (DexFile*, ArtField arrays, ...) are 64-bit.  TBI tags
 *   are stripped from native pointers before use.
 * - Nothing about the ART layout is trusted blindly in production use:
 *   the daemon first runs mode=calibrate against a process that holds a
 *   io.github.mangi.eta.agent.inspect.MuseInspectProbe instance.  Calibration scans for the
 *   probe magics, then *verifies or re-derives* every offset in the
 *   profile (Class / String / array / ArtField / DexCache / DexFile /
 *   WindowManagerGlobal static slot) by checking the actual contents at
 *   candidate offsets and searching neighbouring slots when the expected
 *   slot does not validate.  The resulting profile is cached by the
 *   daemon (keyed by fingerprint/boot_id, handled outside this program)
 *   and passed back in for every other mode.
 * - Field access for application/framework objects is by *name*, resolved
 *   through the class hierarchy and the dex field tables, never by
 *   hard-coded application field offsets.
 * - Every mode is bounded: deadline, output byte cap, depth/field/element
 *   caps, cycle detection, and sensitive-value masking.
 *
 * Build (aarch64 PIE): see README.md.  Host syntax check:
 *   gcc -fsyntax-only -Wall -Wextra muse_inspect.c
 * Offline synthetic-heap self test (host only):
 *   gcc -O1 -DMUSE_INSPECT_SELFTEST -o /tmp/muse_inspect_test muse_inspect.c -lm
 *   echo '{"mode":"_selftest"}' | /tmp/muse_inspect_test
 */
#define _GNU_SOURCE
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <math.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#define MUSE_INSPECT_VERSION "1.2.0"
#define PROBE_CLASS_DOTTED "io.github.mangi.eta.agent.inspect.MuseInspectProbe"
#define PROBE_CLASS_DESC "Lio/github/mangi/eta/agent/inspect/MuseInspectProbe;"
#define PROBE_MAGIC_A 0x4d55534541525431ULL /* "MUSEART1" */
#define PROBE_MAGIC_B 0x4d55534541525432ULL /* "MUSEART2" */
#define PROBE_SENTINEL 0x4d555345u          /* "MUSE" */
#define PROBE_STATIC_MAGIC 0x4d55534553544154ULL /* "MUSESTAT" */
#define PROBE_ASCII "MUSE_ART_PROBE_ASCII"
#define PROBE_CHINESE "Muse\xe9\x80\x8f\xe8\xa7\x86\xe6\x8e\xa2\xe9\x92\x88"

/* ------------------------------------------------------------------ */
/* Small utilities                                                     */
/* ------------------------------------------------------------------ */
static int64_t now_ms(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static char *xstrdup(const char *s) {
  if (!s) return NULL;
  size_t n = strlen(s) + 1;
  char *p = (char *)malloc(n);
  if (p) memcpy(p, s, n);
  return p;
}
static int clampi(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }
static long clampl(long v, long lo, long hi) { return v < lo ? lo : (v > hi ? hi : v); }

/* Dynamic output buffer with a soft byte cap.  Loops that emit items
 * check sb_over() before adding another item so the JSON stays valid. */
typedef struct {
  char *s;
  size_t len, cap, limit;
  int truncated;
} StrBuf;
static void sb_init(StrBuf *b, size_t limit) {
  b->cap = 8192; b->len = 0; b->limit = limit; b->truncated = 0;
  b->s = (char *)malloc(b->cap);
  if (b->s) b->s[0] = 0;
}
static void sb_free(StrBuf *b) { free(b->s); b->s = NULL; b->len = b->cap = 0; }
static int sb_over(StrBuf *b) { return b->limit && b->len >= b->limit; }
static void sb_addn(StrBuf *b, const char *s, size_t n) {
  if (!b->s) return;
  if (b->limit && b->len + n > b->limit + 65536) { b->truncated = 1; return; }
  if (b->len + n + 1 > b->cap) {
    size_t nc = b->cap ? b->cap : 8192;
    while (nc < b->len + n + 1) nc *= 2;
    char *ns = (char *)realloc(b->s, nc);
    if (!ns) { b->truncated = 1; return; }
    b->s = ns; b->cap = nc;
  }
  memcpy(b->s + b->len, s, n);
  b->len += n; b->s[b->len] = 0;
}
static void sb_add(StrBuf *b, const char *s) { if (s) sb_addn(b, s, strlen(s)); }
static void sb_addf(StrBuf *b, const char *fmt, ...) {
  char tmp[1024];
  va_list ap; va_start(ap, fmt);
  int n = vsnprintf(tmp, sizeof(tmp), fmt, ap);
  va_end(ap);
  if (n < 0) return;
  if ((size_t)n < sizeof(tmp)) { sb_addn(b, tmp, (size_t)n); return; }
  char *big = (char *)malloc((size_t)n + 1);
  if (!big) return;
  va_start(ap, fmt);
  vsnprintf(big, (size_t)n + 1, fmt, ap);
  va_end(ap);
  sb_addn(b, big, (size_t)n);
  free(big);
}
/* Append s as a quoted, escaped JSON string.  Invalid UTF-8 bytes are
 * emitted as \ufffd so the output is always valid JSON text. */
static void sb_json_str(StrBuf *b, const char *s) {
  sb_addn(b, "\"", 1);
  if (!s) { sb_addn(b, "\"", 1); return; }
  const unsigned char *p = (const unsigned char *)s;
  while (*p) {
    unsigned char c = *p;
    if (c == '"' || c == '\\') { char t[2] = {'\\', (char)c}; sb_addn(b, t, 2); p++; }
    else if (c == '\n') { sb_add(b, "\\n"); p++; }
    else if (c == '\r') { sb_add(b, "\\r"); p++; }
    else if (c == '\t') { sb_add(b, "\\t"); p++; }
    else if (c == '\b') { sb_add(b, "\\b"); p++; }
    else if (c == '\f') { sb_add(b, "\\f"); p++; }
    else if (c < 0x20) { sb_addf(b, "\\u%04x", c); p++; }
    else if (c < 0x80) { sb_addn(b, (const char *)p, 1); p++; }
    else {
      int need = (c >= 0xf0) ? 3 : (c >= 0xe0) ? 2 : (c >= 0xc0) ? 1 : -1;
      int ok = need > 0;
      for (int i = 1; ok && i <= need; i++) if ((p[i] & 0xc0) != 0x80) ok = 0;
      if (ok) { sb_addn(b, (const char *)p, (size_t)need + 1); p += need + 1; }
      else { sb_add(b, "\\ufffd"); p++; }
    }
  }
  sb_addn(b, "\"", 1);
}
static void sb_addr(StrBuf *b, uint64_t a) { sb_addf(b, "\"0x%" PRIx64 "\"", a); }

/* UTF-8 encode one code point; returns bytes written (buf >= 4). */
static int utf8_encode(char *buf, uint32_t cp) {
  if (cp < 0x80) { buf[0] = (char)cp; return 1; }
  if (cp < 0x800) { buf[0] = (char)(0xc0 | (cp >> 6)); buf[1] = (char)(0x80 | (cp & 0x3f)); return 2; }
  if (cp < 0x10000) {
    buf[0] = (char)(0xe0 | (cp >> 12)); buf[1] = (char)(0x80 | ((cp >> 6) & 0x3f));
    buf[2] = (char)(0x80 | (cp & 0x3f)); return 3;
  }
  buf[0] = (char)(0xf0 | (cp >> 18)); buf[1] = (char)(0x80 | ((cp >> 12) & 0x3f));
  buf[2] = (char)(0x80 | ((cp >> 6) & 0x3f)); buf[3] = (char)(0x80 | (cp & 0x3f));
  return 4;
}
static int contains_ci(const char *hay, const char *needle) {
  if (!hay || !needle || !*needle) return 0;
  size_t hn = strlen(hay), nn = strlen(needle);
  if (nn > hn) return 0;
  for (size_t i = 0; i + nn <= hn; i++)
    if (strncasecmp(hay + i, needle, nn) == 0) return 1;
  return 0;
}
static int starts_with(const char *s, const char *pre) {
  return s && pre && strncmp(s, pre, strlen(pre)) == 0;
}
static int ends_with(const char *s, const char *suf) {
  if (!s || !suf) return 0;
  size_t a = strlen(s), b = strlen(suf);
  return a >= b && strcmp(s + a - b, suf) == 0;
}

/* ------------------------------------------------------------------ */
/* Minimal JSON DOM parser (requests only; bounded depth/node count)   */
/* ------------------------------------------------------------------ */
enum { J_NULL, J_BOOL, J_NUM, J_STR, J_ARR, J_OBJ };
typedef struct JVal {
  int type;
  int boolean;
  double num;
  long long inum;
  int is_int;
  char *str;
  struct JVal **items;
  char **keys; /* object only, parallel to items */
  int n, cap;
} JVal;
typedef struct { const char *p, *end; int depth, nodes, err; } JParse;

static JVal *jnew(JParse *ps, int type) {
  if (++ps->nodes > 200000) { ps->err = 1; return NULL; }
  JVal *v = (JVal *)calloc(1, sizeof(JVal));
  if (!v) { ps->err = 1; return NULL; }
  v->type = type;
  return v;
}
static void jfree(JVal *v) {
  if (!v) return;
  free(v->str);
  for (int i = 0; i < v->n; i++) { jfree(v->items[i]); if (v->keys) free(v->keys[i]); }
  free(v->items); free(v->keys); free(v);
}
static void jskip(JParse *ps) {
  while (ps->p < ps->end && (*ps->p == ' ' || *ps->p == '\t' || *ps->p == '\n' || *ps->p == '\r')) ps->p++;
}
static int jhex4(JParse *ps, uint32_t *out) {
  if (ps->end - ps->p < 4) return 0;
  uint32_t v = 0;
  for (int i = 0; i < 4; i++) {
    char c = ps->p[i]; v <<= 4;
    if (c >= '0' && c <= '9') v |= (uint32_t)(c - '0');
    else if (c >= 'a' && c <= 'f') v |= (uint32_t)(c - 'a' + 10);
    else if (c >= 'A' && c <= 'F') v |= (uint32_t)(c - 'A' + 10);
    else return 0;
  }
  ps->p += 4; *out = v; return 1;
}
static char *jparse_string_raw(JParse *ps) {
  if (ps->p >= ps->end || *ps->p != '"') { ps->err = 1; return NULL; }
  ps->p++;
  size_t cap = 64, len = 0;
  char *buf = (char *)malloc(cap);
  if (!buf) { ps->err = 1; return NULL; }
  while (ps->p < ps->end && *ps->p != '"') {
    unsigned char c = (unsigned char)*ps->p;
    char enc[4]; int en = 0;
    if (c == '\\') {
      ps->p++;
      if (ps->p >= ps->end) { free(buf); ps->err = 1; return NULL; }
      char e = *ps->p++;
      switch (e) {
        case '"': enc[en++] = '"'; break;
        case '\\': enc[en++] = '\\'; break;
        case '/': enc[en++] = '/'; break;
        case 'b': enc[en++] = '\b'; break;
        case 'f': enc[en++] = '\f'; break;
        case 'n': enc[en++] = '\n'; break;
        case 'r': enc[en++] = '\r'; break;
        case 't': enc[en++] = '\t'; break;
        case 'u': {
          uint32_t cp;
          if (!jhex4(ps, &cp)) { free(buf); ps->err = 1; return NULL; }
          if (cp >= 0xd800 && cp <= 0xdbff && ps->end - ps->p >= 6 &&
              ps->p[0] == '\\' && ps->p[1] == 'u') {
            const char *save = ps->p; ps->p += 2; uint32_t lo;
            if (jhex4(ps, &lo) && lo >= 0xdc00 && lo <= 0xdfff)
              cp = 0x10000 + ((cp - 0xd800) << 10) + (lo - 0xdc00);
            else ps->p = save;
          }
          if (cp == 0) cp = 0xfffd;
          en = utf8_encode(enc, cp);
          break;
        }
        default: free(buf); ps->err = 1; return NULL;
      }
    } else if (c < 0x20) { free(buf); ps->err = 1; return NULL; }
    else { enc[en++] = (char)c; ps->p++; }
    if (len + (size_t)en + 1 > cap) {
      cap *= 2;
      char *nb = (char *)realloc(buf, cap);
      if (!nb) { free(buf); ps->err = 1; return NULL; }
      buf = nb;
    }
    memcpy(buf + len, enc, (size_t)en); len += (size_t)en;
    if (len > (1u << 20)) { free(buf); ps->err = 1; return NULL; }
  }
  if (ps->p >= ps->end) { free(buf); ps->err = 1; return NULL; }
  ps->p++; /* closing quote */
  buf[len] = 0;
  return buf;
}
static JVal *jparse_value(JParse *ps);
static int jpush(JParse *ps, JVal *parent, char *key, JVal *child) {
  if (parent->n >= parent->cap) {
    int nc = parent->cap ? parent->cap * 2 : 8;
    JVal **ni = (JVal **)realloc(parent->items, sizeof(JVal *) * (size_t)nc);
    if (!ni) { ps->err = 1; return 0; }
    parent->items = ni;
    if (parent->type == J_OBJ) {
      char **nk = (char **)realloc(parent->keys, sizeof(char *) * (size_t)nc);
      if (!nk) { ps->err = 1; return 0; }
      parent->keys = nk;
    }
    parent->cap = nc;
  }
  parent->items[parent->n] = child;
  if (parent->type == J_OBJ) parent->keys[parent->n] = key;
  parent->n++;
  return 1;
}
static JVal *jparse_value(JParse *ps) {
  if (ps->err || ++ps->depth > 64) { ps->err = 1; return NULL; }
  jskip(ps);
  JVal *v = NULL;
  if (ps->p >= ps->end) { ps->err = 1; goto done; }
  char c = *ps->p;
  if (c == '{') {
    ps->p++; v = jnew(ps, J_OBJ);
    if (!v) goto done;
    jskip(ps);
    if (ps->p < ps->end && *ps->p == '}') { ps->p++; goto done; }
    for (;;) {
      jskip(ps);
      char *key = jparse_string_raw(ps);
      if (!key) { ps->err = 1; goto done; }
      jskip(ps);
      if (ps->p >= ps->end || *ps->p != ':') { free(key); ps->err = 1; goto done; }
      ps->p++;
      JVal *child = jparse_value(ps);
      if (!child || !jpush(ps, v, key, child)) { free(key); jfree(child); ps->err = 1; goto done; }
      jskip(ps);
      if (ps->p < ps->end && *ps->p == ',') { ps->p++; continue; }
      if (ps->p < ps->end && *ps->p == '}') { ps->p++; break; }
      ps->err = 1; goto done;
    }
  } else if (c == '[') {
    ps->p++; v = jnew(ps, J_ARR);
    if (!v) goto done;
    jskip(ps);
    if (ps->p < ps->end && *ps->p == ']') { ps->p++; goto done; }
    for (;;) {
      JVal *child = jparse_value(ps);
      if (!child || !jpush(ps, v, NULL, child)) { jfree(child); ps->err = 1; goto done; }
      jskip(ps);
      if (ps->p < ps->end && *ps->p == ',') { ps->p++; continue; }
      if (ps->p < ps->end && *ps->p == ']') { ps->p++; break; }
      ps->err = 1; goto done;
    }
  } else if (c == '"') {
    char *s = jparse_string_raw(ps);
    if (!s) { ps->err = 1; goto done; }
    v = jnew(ps, J_STR);
    if (!v) { free(s); goto done; }
    v->str = s;
  } else if (strncmp(ps->p, "true", 4) == 0 && ps->end - ps->p >= 4) {
    ps->p += 4; v = jnew(ps, J_BOOL); if (v) v->boolean = 1;
  } else if (strncmp(ps->p, "false", 5) == 0 && ps->end - ps->p >= 5) {
    ps->p += 5; v = jnew(ps, J_BOOL);
  } else if (strncmp(ps->p, "null", 4) == 0 && ps->end - ps->p >= 4) {
    ps->p += 4; v = jnew(ps, J_NULL);
  } else {
    char *endp = NULL;
    double d = strtod(ps->p, &endp);
    if (endp == ps->p || endp > ps->end) { ps->err = 1; goto done; }
    v = jnew(ps, J_NUM);
    if (!v) goto done;
    v->num = d;
    /* integer if the token has no fraction/exponent */
    v->is_int = 1;
    for (const char *q = ps->p; q < endp; q++)
      if (*q == '.' || *q == 'e' || *q == 'E') v->is_int = 0;
    v->inum = (long long)d;
    if (v->is_int) {
      errno = 0;
      long long iv = strtoll(ps->p, NULL, 10);
      if (errno == 0) v->inum = iv;
    }
    ps->p = endp;
  }
done:
  ps->depth--;
  if (ps->err) { jfree(v); return NULL; }
  return v;
}
static JVal *jparse(const char *text, size_t len) {
  JParse ps = {text, text + len, 0, 0, 0};
  JVal *v = jparse_value(&ps);
  if (!v) return NULL;
  jskip(&ps);
  if (ps.p != ps.end) { jfree(v); return NULL; }
  return v;
}
static JVal *jget(JVal *obj, const char *key) {
  if (!obj || obj->type != J_OBJ) return NULL;
  for (int i = 0; i < obj->n; i++)
    if (strcmp(obj->keys[i], key) == 0) return obj->items[i];
  return NULL;
}
static JVal *jget_any(JVal *obj, const char *const *keys, int nkeys) {
  for (int i = 0; i < nkeys; i++) {
    JVal *v = jget(obj, keys[i]);
    if (v) return v;
  }
  return NULL;
}
#define JANY(obj, ...) jget_any(obj, (const char *const[]){__VA_ARGS__}, \
                                (int)(sizeof((const char *const[]){__VA_ARGS__}) / sizeof(const char *)))
static const char *jstr(JVal *obj, const char *key) {
  JVal *v = jget(obj, key);
  return (v && v->type == J_STR) ? v->str : NULL;
}
static long long jll(JVal *obj, const char *key, long long dflt) {
  JVal *v = jget(obj, key);
  if (!v) return dflt;
  if (v->type == J_NUM) return v->is_int ? v->inum : (long long)v->num;
  if (v->type == J_STR) return strtoll(v->str, NULL, 0);
  if (v->type == J_BOOL) return v->boolean;
  return dflt;
}
static int jbool(JVal *obj, const char *key, int dflt) {
  JVal *v = jget(obj, key);
  if (!v) return dflt;
  if (v->type == J_BOOL) return v->boolean;
  if (v->type == J_NUM) return v->num != 0;
  if (v->type == J_STR) return strcmp(v->str, "true") == 0 || strcmp(v->str, "1") == 0;
  return dflt;
}
static int parse_u64_str(const char *s, uint64_t *out) {
  if (!s || !*s) return 0;
  errno = 0;
  char *e = NULL;
  unsigned long long v = strtoull(s, &e, 0);
  if (errno || e == s || (e && *e)) return 0;
  *out = (uint64_t)v;
  return 1;
}
static int jval_u64(JVal *v, uint64_t *out) {
  if (!v) return 0;
  if (v->type == J_NUM) { *out = (uint64_t)(v->is_int ? v->inum : (long long)v->num); return 1; }
  if (v->type == J_STR) return parse_u64_str(v->str, out);
  return 0;
}

/* ------------------------------------------------------------------ */
/* Profile: every ART layout offset the engine relies on.  Defaults    */
/* are the candidate layout measured on Android 16 (realme GT8 Pro);   */
/* calibrate verifies/re-derives them and the daemon caches the        */
/* result.  Other modes must be given the calibrated profile.          */
/* ------------------------------------------------------------------ */
typedef struct {
  int klass_off, lock_off;
  int class_loader_off, class_component_off, class_dex_cache_off,
      class_ext_data_off, class_if_table_off, class_name_off,
      class_super_off, class_vtable_off, class_ifields_off,
      class_methods_off, class_access_off, class_flags_off,
      class_size_off, class_copied_methods_off, class_dex_def_off,
      class_dex_type_off, class_num_ref_i_off, class_num_ref_s_off,
      class_object_size_off, class_primitive_off, class_ref_offsets_off,
      class_status_off;
  int class_sfields_off; /* -1: no separate static-field array found */
  int artfield_size, artfield_decl_off, artfield_access_off,
      artfield_dex_idx_off, artfield_offset_off, artfield_array_data_off;
  int dexcache_loader_off, dexcache_location_off, dexcache_dexfile_off;
  int dexfile_begin_off, dexfile_size_off;
  int string_count_off, string_hash_off, string_data_off;
  int array_length_off, array_data_off;
  uint64_t boot_image_base;
  uint64_t wmg_class_addr;
  int wmg_sdefault_off; /* -1 unknown */
} Profile;
static void profile_defaults(Profile *p) {
  memset(p, 0, sizeof(*p));
  p->klass_off = 0; p->lock_off = 4;
  p->class_loader_off = 8; p->class_component_off = 12;
  p->class_dex_cache_off = 16; p->class_ext_data_off = 20;
  p->class_if_table_off = 24; p->class_name_off = 28;
  p->class_super_off = 32; p->class_vtable_off = 36;
  p->class_ifields_off = 40; p->class_methods_off = 48;
  p->class_access_off = 56; p->class_flags_off = 60;
  p->class_size_off = 64; p->class_copied_methods_off = 68;
  p->class_dex_def_off = 72; p->class_dex_type_off = 76;
  p->class_num_ref_i_off = 80; p->class_num_ref_s_off = 84;
  p->class_object_size_off = 88; p->class_primitive_off = 96;
  p->class_ref_offsets_off = 100; p->class_status_off = 104;
  p->class_sfields_off = -1;
  p->artfield_size = 16; p->artfield_decl_off = 0;
  p->artfield_access_off = 4; p->artfield_dex_idx_off = 8;
  p->artfield_offset_off = 12; p->artfield_array_data_off = 4;
  p->dexcache_loader_off = 8; p->dexcache_location_off = 12;
  p->dexcache_dexfile_off = 16;
  p->dexfile_begin_off = 8; p->dexfile_size_off = 32;
  p->string_count_off = 8; p->string_hash_off = 12; p->string_data_off = 16;
  p->array_length_off = 8; p->array_data_off = 12;
  p->boot_image_base = 0; p->wmg_class_addr = 0; p->wmg_sdefault_off = -1;
}
/* name -> field table so profile load/emit stay in sync. */
typedef struct { const char *name; size_t off; int is_addr; } ProfField;
#define PF(n, f) {n, offsetof(Profile, f), 0}
#define PFA(n, f) {n, offsetof(Profile, f), 1}
static const ProfField kProfFields[] = {
  PF("klass_off", klass_off), PF("lock_off", lock_off),
  PF("class_loader_off", class_loader_off),
  PF("class_component_off", class_component_off),
  PF("class_dex_cache_off", class_dex_cache_off),
  PF("class_ext_data_off", class_ext_data_off),
  PF("class_if_table_off", class_if_table_off),
  PF("class_name_off", class_name_off),
  PF("class_super_off", class_super_off),
  PF("class_vtable_off", class_vtable_off),
  PF("class_ifields_off", class_ifields_off),
  PF("class_methods_off", class_methods_off),
  PF("class_access_off", class_access_off),
  PF("class_flags_off", class_flags_off),
  PF("class_size_off", class_size_off),
  PF("class_copied_methods_off", class_copied_methods_off),
  PF("class_dex_def_off", class_dex_def_off),
  PF("class_dex_type_off", class_dex_type_off),
  PF("class_num_ref_i_off", class_num_ref_i_off),
  PF("class_num_ref_s_off", class_num_ref_s_off),
  PF("class_object_size_off", class_object_size_off),
  PF("class_primitive_off", class_primitive_off),
  PF("class_ref_offsets_off", class_ref_offsets_off),
  PF("class_status_off", class_status_off),
  PF("class_sfields_off", class_sfields_off),
  PF("artfield_size", artfield_size),
  PF("artfield_decl_off", artfield_decl_off),
  PF("artfield_access_off", artfield_access_off),
  PF("artfield_dex_idx_off", artfield_dex_idx_off),
  PF("artfield_offset_off", artfield_offset_off),
  PF("artfield_array_data_off", artfield_array_data_off),
  PF("dexcache_loader_off", dexcache_loader_off),
  PF("dexcache_location_off", dexcache_location_off),
  PF("dexcache_dexfile_off", dexcache_dexfile_off),
  PF("dexfile_begin_off", dexfile_begin_off),
  PF("dexfile_size_off", dexfile_size_off),
  PF("string_count_off", string_count_off),
  PF("string_hash_off", string_hash_off),
  PF("string_data_off", string_data_off),
  PF("array_length_off", array_length_off),
  PF("array_data_off", array_data_off),
  PFA("boot_image_base", boot_image_base),
  PFA("wmg_class_addr", wmg_class_addr),
  PF("wmg_sdefault_off", wmg_sdefault_off),
};
#undef PF
#undef PFA
static void profile_load(Profile *p, JVal *obj) {
  if (!obj || obj->type != J_OBJ) return;
  for (size_t i = 0; i < sizeof(kProfFields) / sizeof(kProfFields[0]); i++) {
    const ProfField *f = &kProfFields[i];
    JVal *v = jget(obj, f->name);
    if (!v) {
      /* camelCase aliases for the two address fields */
      if (strcmp(f->name, "boot_image_base") == 0) v = jget(obj, "bootImageBase");
      else if (strcmp(f->name, "wmg_class_addr") == 0) v = jget(obj, "wmgClassAddr");
      else if (strcmp(f->name, "wmg_sdefault_off") == 0) v = jget(obj, "wmgSdefaultOffset");
    }
    if (!v) continue;
    uint64_t u;
    if (!jval_u64(v, &u)) {
      if (v->type == J_NUM && v->num < 0 && !f->is_addr)
        *(int *)((char *)p + f->off) = (int)v->num;
      continue;
    }
    if (f->is_addr) *(uint64_t *)((char *)p + f->off) = u;
    else *(int *)((char *)p + f->off) = (int)u;
  }
}
static void profile_emit(StrBuf *b, const Profile *p) {
  sb_add(b, "{");
  int first = 1;
  for (size_t i = 0; i < sizeof(kProfFields) / sizeof(kProfFields[0]); i++) {
    const ProfField *f = &kProfFields[i];
    if (!first) sb_add(b, ",");
    first = 0;
    sb_json_str(b, f->name); sb_add(b, ":");
    if (f->is_addr) sb_addr(b, *(const uint64_t *)((const char *)p + f->off));
    else sb_addf(b, "%d", *(const int *)((const char *)p + f->off));
  }
  sb_add(b, "}");
}

/* ------------------------------------------------------------------ */
/* Process context, maps, memory reader                                */
/* ------------------------------------------------------------------ */
enum {
  R_OTHER = 0, R_MAIN, R_LARGE, R_ALLOC, R_ZYGOTE, R_NONMOVING,
  R_IMAGE, R_BOOTART, R_ANON_RW
};
typedef struct {
  uint64_t start, end, file_off;
  char perms[5];
  char *path;
  int kind;
} Region;
typedef struct {
  int pid;
  long long starttime;
  int64_t req_start_ms, deadline_ms;
  size_t max_output;
  Profile prof;
  int prof_loaded;
  Region *regs;
  int nreg, regcap;
  int mem_fd, pagemap_fd;
  long read_calls, read_fails;
  uint64_t read_bytes;
  /* synthetic-heap backend, only used by the compile-time self test */
  int fake;
  uint64_t fake_base;
  size_t fake_size;
  unsigned char *fake_mem;
} Ctx;
static Ctx G;
static int deadline_exceeded(void) { return now_ms() >= G.deadline_ms; }
static uint64_t untag(uint64_t a) { return a & 0x00ffffffffffffffULL; }

static int region_kind_of(const char *path, const char *perms) {
  if (!path || !*path) return (perms[0] == 'r' && perms[1] == 'w') ? R_ANON_RW : R_OTHER;
  if (strstr(path, "main space")) return R_MAIN;
  if (strstr(path, "large object space")) return R_LARGE;
  if (strstr(path, "alloc space")) return R_ALLOC;
  if (strstr(path, "zygote space")) return R_ZYGOTE;
  if (strstr(path, "non moving space")) return R_NONMOVING;
  if (strstr(path, "boot.art") || (strstr(path, "boot-") && strstr(path, ".art"))) return R_BOOTART;
  if (ends_with(path, ".art")) return R_IMAGE;
  return R_OTHER;
}
static void regions_clear(void) {
  for (int i = 0; i < G.nreg; i++) free(G.regs[i].path);
  free(G.regs); G.regs = NULL; G.nreg = G.regcap = 0;
}
static int load_maps(void) {
  regions_clear();
  if (G.fake) {
    G.regs = (Region *)calloc(1, sizeof(Region));
    if (!G.regs) return 0;
    G.nreg = G.regcap = 1;
    G.regs[0].start = G.fake_base;
    G.regs[0].end = G.fake_base + G.fake_size;
    memcpy(G.regs[0].perms, "rw-p", 5);
    G.regs[0].path = xstrdup("[anon:dalvik-main space]");
    G.regs[0].kind = R_MAIN;
    return 1;
  }
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/maps", G.pid);
  FILE *f = fopen(path, "r");
  if (!f) return 0;
  char *line = NULL; size_t cap = 0;
  while (getline(&line, &cap, f) > 0) {
    uint64_t start, end, off;
    char perms[8] = {0};
    int consumed = 0;
    if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s %" SCNx64 " %*s %*s %n",
               &start, &end, perms, &off, &consumed) < 4) continue;
    const char *p = line + consumed;
    while (*p == ' ' || *p == '\t') p++;
    char *pathname = xstrdup(p);
    if (pathname) {
      size_t L = strlen(pathname);
      while (L && (pathname[L - 1] == '\n' || pathname[L - 1] == '\r')) pathname[--L] = 0;
    }
    if (G.nreg >= G.regcap) {
      int nc = G.regcap ? G.regcap * 2 : 256;
      Region *nr = (Region *)realloc(G.regs, sizeof(Region) * (size_t)nc);
      if (!nr) { free(pathname); break; }
      G.regs = nr; G.regcap = nc;
    }
    Region *r = &G.regs[G.nreg++];
    r->start = start; r->end = end; r->file_off = off;
    memset(r->perms, 0, sizeof(r->perms));
    memcpy(r->perms, perms, strlen(perms) < 4 ? strlen(perms) : 4);
    r->path = pathname;
    r->kind = region_kind_of(pathname, perms);
  }
  free(line);
  fclose(f);
  return G.nreg > 0;
}
static long long load_starttime(int pid) {
  if (G.fake) return G.starttime;
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/stat", pid);
  FILE *f = fopen(path, "r");
  if (!f) return -1;
  char buf[4096];
  size_t n = fread(buf, 1, sizeof(buf) - 1, f);
  fclose(f);
  if (!n) return -1;
  buf[n] = 0;
  /* comm may contain spaces/parens: fields resume after the last ')'.
   * starttime is field 22 overall, i.e. the 20th token after comm. */
  char *rp = strrchr(buf, ')');
  if (!rp) return -1;
  char *p = rp + 1;
  for (int field = 3; field <= 22; field++) {
    while (*p == ' ') p++;
    if (!*p) return -1;
    if (field == 22) return strtoll(p, NULL, 10);
    while (*p && *p != ' ') p++;
  }
  return -1;
}
static Region *region_of(uint64_t addr) {
  /* maps are sorted; binary search */
  int lo = 0, hi = G.nreg - 1;
  while (lo <= hi) {
    int mid = (lo + hi) / 2;
    if (addr < G.regs[mid].start) hi = mid - 1;
    else if (addr >= G.regs[mid].end) lo = mid + 1;
    else return &G.regs[mid];
  }
  return NULL;
}
static int addr_readable(uint64_t addr) {
  if (G.fake) return addr >= G.fake_base && addr < G.fake_base + G.fake_size;
  Region *r = region_of(addr);
  return r && r->perms[0] == 'r';
}
static void reader_open(void) {
  if (G.mem_fd >= 0) { close(G.mem_fd); G.mem_fd = -1; }
  if (G.pagemap_fd >= 0) { close(G.pagemap_fd); G.pagemap_fd = -1; }
  if (G.fake || G.pid <= 0) return;
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/mem", G.pid);
  G.mem_fd = open(path, O_RDONLY | O_CLOEXEC);
  snprintf(path, sizeof(path), "/proc/%d/pagemap", G.pid);
  G.pagemap_fd = open(path, O_RDONLY | O_CLOEXEC);
}
/* Read up to len bytes; returns bytes actually read (may be short at a
 * region boundary).  Never writes to the target. */
static ssize_t read_mem(uint64_t addr, void *buf, size_t len) {
  addr = untag(addr);
  if (!len) return 0;
  G.read_calls++;
  if (G.fake) {
    if (addr < G.fake_base || addr >= G.fake_base + G.fake_size) { G.read_fails++; return -1; }
    size_t avail = (size_t)(G.fake_base + G.fake_size - addr);
    if (len > avail) len = avail;
    memcpy(buf, G.fake_mem + (addr - G.fake_base), len);
    G.read_bytes += len;
    return (ssize_t)len;
  }
  size_t done = 0;
  while (done < len) {
    struct iovec local = {(char *)buf + done, len - done};
    struct iovec remote = {(void *)(uintptr_t)(addr + done), len - done};
    ssize_t r = process_vm_readv(G.pid, &local, 1, &remote, 1, 0);
    if (r > 0) { done += (size_t)r; continue; }
    if (r == 0) break;
    if (errno == EINTR) continue;
    break; /* fall through to /proc/pid/mem */
  }
  if (done < len && G.mem_fd >= 0) {
    while (done < len) {
      ssize_t r = pread(G.mem_fd, (char *)buf + done, len - done,
                        (off_t)(addr + done));
      if (r > 0) { done += (size_t)r; continue; }
      if (r < 0 && errno == EINTR) continue;
      break;
    }
  }
  if (done == 0) { G.read_fails++; return -1; }
  G.read_bytes += done;
  return (ssize_t)done;
}
static int read_full(uint64_t addr, void *buf, size_t len) {
  return read_mem(addr, buf, len) == (ssize_t)len;
}
static int rd_u32(uint64_t addr, uint32_t *out) {
  return read_full(addr, out, 4);
}
static int rd_i32(uint64_t addr, int32_t *out) { return read_full(addr, out, 4); }
static int rd_u64(uint64_t addr, uint64_t *out) { return read_full(addr, out, 8); }
static int rd_ref(uint64_t addr, uint64_t *out) {
  uint32_t v;
  if (!rd_u32(addr, &v)) return 0;
  *out = untag(v);
  return 1;
}
static int rd_ptr64(uint64_t addr, uint64_t *out) {
  uint64_t v;
  if (!rd_u64(addr, &v)) return 0;
  *out = untag(v);
  return 1;
}
static uint32_t buf_u32(const unsigned char *b, int off) {
  uint32_t v; memcpy(&v, b + off, 4); return v;
}
static uint64_t buf_u64(const unsigned char *b, int off) {
  uint64_t v; memcpy(&v, b + off, 8); return v;
}
static uint64_t buf_ref(const unsigned char *b, int off) { return untag(buf_u32(b, off)); }
/* Object identity in output: ref binds pid + process starttime + addr,
 * so a stale ref from a previous incarnation of the pid is rejected. */
static void emit_ref(StrBuf *b, uint64_t addr) {
  sb_addf(b, "\"art://%d/%lld/0x%" PRIx64 "\"", G.pid, G.starttime, addr);
}
static int parse_ref_str(const char *s, uint64_t *addr_out, char *err, size_t errcap) {
  if (!s || !*s) { snprintf(err, errcap, "empty ref"); return 0; }
  if (starts_with(s, "art://")) {
    long pid; long long st; unsigned long long a; char tail;
    if (sscanf(s, "art://%ld/%lld/%llx%c", &pid, &st, &a, &tail) != 3 &&
        sscanf(s, "art://%ld/%lld/0x%llx%c", &pid, &st, &a, &tail) != 3) {
      /* sscanf %llx already accepts an optional 0x; the check above is
       * only about the exact field count. */
      snprintf(err, errcap, "malformed art:// ref");
      return 0;
    }
    if ((int)pid != G.pid || st != G.starttime) {
      snprintf(err, errcap,
               "stale ref: bound to pid %ld starttime %lld, current pid %d starttime %lld",
               pid, st, G.pid, G.starttime);
      return 0;
    }
    *addr_out = untag((uint64_t)a);
    return 1;
  }
  uint64_t a;
  if (!parse_u64_str(s, &a)) { snprintf(err, errcap, "malformed ref/addr"); return 0; }
  *addr_out = untag(a);
  return 1;
}
static int request_ref(JVal *req, uint64_t *addr_out, char *err, size_t errcap) {
  JVal *v = JANY(req, "ref", "target_ref", "object_ref", "addr", "address", "target");
  if (!v) { snprintf(err, errcap, "missing ref/target_ref"); return 0; }
  if (v->type == J_NUM) { *addr_out = untag((uint64_t)(long long)v->num); return 1; }
  if (v->type == J_STR) return parse_ref_str(v->str, addr_out, err, errcap);
  snprintf(err, errcap, "ref must be a string or number");
  return 0;
}
static int is_sensitive_name(const char *name) {
  if (!name) return 0;
  static const char *const words[] = {
    "password", "passwd", "pwd", "pin", "token", "secret", "credential",
    "auth", "cookie", "session", "privatekey", "private_key", "apikey",
    "api_key", "accesskey", "access_key", "otp", "cvv", "cardnumber",
    "card_number", NULL
  };
  for (int i = 0; words[i]; i++) if (contains_ci(name, words[i])) return 1;
  return 0;
}
static int value_looks_sensitive(const char *v) {
  if (!v) return 0;
  return contains_ci(v, "password=") || contains_ci(v, "passwd=") ||
         contains_ci(v, "token=") || contains_ci(v, "secret=") ||
         contains_ci(v, "authorization:") || contains_ci(v, "bearer ");
}

/* ------------------------------------------------------------------ */
/* Dex / compact-dex parsing (read on demand from the target)          */
/* ------------------------------------------------------------------ */
typedef struct DexInfo {
  uint64_t begin;
  uint32_t size;
  int is_cdex;
  uint32_t string_ids_size, string_ids_off;
  uint32_t type_ids_size, type_ids_off;
  uint32_t field_ids_size, field_ids_off;
  uint32_t method_ids_size, method_ids_off;
  uint32_t class_defs_size, class_defs_off;
  int32_t *def_by_type; /* lazily built: type_idx -> class_def index */
  struct DexInfo *next;
} DexInfo;
#define DEX_HASH_SIZE 1024
static DexInfo *g_dex_hash[DEX_HASH_SIZE];

static DexInfo *load_dex(uint64_t begin, uint32_t size_hint) {
  begin = untag(begin);
  if (!begin) return NULL;
  unsigned h = (unsigned)((begin >> 4) & (DEX_HASH_SIZE - 1));
  for (DexInfo *d = g_dex_hash[h]; d; d = d->next)
    if (d->begin == begin) return d;
  unsigned char hdr[112];
  if (!read_full(begin, hdr, sizeof(hdr))) return NULL;
  int is_dex = memcmp(hdr, "dex\n", 4) == 0;
  int is_cdex = memcmp(hdr, "cdex", 4) == 0;
  if (!is_dex && !is_cdex) return NULL;
  uint32_t file_size = buf_u32(hdr, 32);
  uint32_t header_size = buf_u32(hdr, 36);
  uint32_t endian = buf_u32(hdr, 40);
  if (endian != 0x12345678u) return NULL;
  if (header_size < 0x70 || header_size > 0x1000) return NULL;
  if (file_size < header_size || file_size > (512u << 20)) return NULL;
  DexInfo *d = (DexInfo *)calloc(1, sizeof(DexInfo));
  if (!d) return NULL;
  d->begin = begin;
  d->size = size_hint && size_hint >= file_size ? size_hint : file_size;
  d->is_cdex = is_cdex;
  d->string_ids_size = buf_u32(hdr, 56); d->string_ids_off = buf_u32(hdr, 60);
  d->type_ids_size = buf_u32(hdr, 64);   d->type_ids_off = buf_u32(hdr, 68);
  d->field_ids_size = buf_u32(hdr, 80);  d->field_ids_off = buf_u32(hdr, 84);
  d->method_ids_size = buf_u32(hdr, 88); d->method_ids_off = buf_u32(hdr, 92);
  d->class_defs_size = buf_u32(hdr, 96); d->class_defs_off = buf_u32(hdr, 100);
  /* Bounds-check every table against the file size. */
  struct { uint32_t size, off, item; } tabs[] = {
    {d->string_ids_size, d->string_ids_off, 4},
    {d->type_ids_size, d->type_ids_off, 4},
    {d->field_ids_size, d->field_ids_off, 8},
    {d->method_ids_size, d->method_ids_off, 8},
    {d->class_defs_size, d->class_defs_off, 32},
  };
  for (size_t i = 0; i < sizeof(tabs) / sizeof(tabs[0]); i++) {
    if (tabs[i].size > (1u << 22)) { free(d); return NULL; }
    if (tabs[i].size && (tabs[i].off >= file_size ||
        (uint64_t)tabs[i].off + (uint64_t)tabs[i].size * tabs[i].item > file_size)) {
      free(d); return NULL;
    }
  }
  d->next = g_dex_hash[h];
  g_dex_hash[h] = d;
  return d;
}
static int dex_read_uleb(uint64_t addr, uint32_t *out, int *consumed) {
  uint32_t v = 0; int shift = 0;
  for (int i = 0; i < 5; i++) {
    unsigned char c;
    if (!read_full(addr + (uint64_t)i, &c, 1)) return 0;
    v |= (uint32_t)(c & 0x7f) << shift;
    if (!(c & 0x80)) { *out = v; *consumed = i + 1; return 1; }
    shift += 7;
  }
  return 0;
}
/* Decode a MUTF-8 dex string into UTF-8 in buf. */
static int dex_string(DexInfo *d, uint32_t idx, char *buf, size_t cap) {
  if (!d || idx >= d->string_ids_size || cap < 2) return 0;
  uint32_t off;
  if (!rd_u32(d->begin + d->string_ids_off + (uint64_t)idx * 4, &off)) return 0;
  if (off >= d->size) return 0;
  uint32_t utf16_len = 0; int consumed = 0;
  if (!dex_read_uleb(d->begin + off, &utf16_len, &consumed)) return 0;
  if (utf16_len > (1u << 20)) return 0;
  uint64_t data = d->begin + off + (uint64_t)consumed;
  size_t max_bytes = utf16_len * 3 + 8;
  if (max_bytes > 65536) max_bytes = 65536;
  unsigned char *raw = (unsigned char *)malloc(max_bytes + 1);
  if (!raw) return 0;
  ssize_t got = read_mem(data, raw, max_bytes);
  if (got <= 0) { free(raw); return 0; }
  size_t out = 0;
  uint32_t units = 0;
  for (ssize_t i = 0; i < got && raw[i] && units < utf16_len;) {
    unsigned char c = raw[i];
    uint32_t cp; int adv;
    if (c < 0x80) { cp = c; adv = 1; }
    else if ((c & 0xe0) == 0xc0 && i + 1 < got) {
      cp = ((uint32_t)(c & 0x1f) << 6) | (raw[i + 1] & 0x3f); adv = 2;
    } else if ((c & 0xf0) == 0xe0 && i + 2 < got) {
      cp = ((uint32_t)(c & 0x0f) << 12) | ((uint32_t)(raw[i + 1] & 0x3f) << 6) |
           (raw[i + 2] & 0x3f);
      adv = 3;
    } else { cp = 0xfffd; adv = 1; }
    i += adv; units++;
    if (cp >= 0xd800 && cp <= 0xdbff) {
      /* surrogate pair encoded as two 3-byte MUTF-8 sequences */
      if (i + 2 < got && (raw[i] & 0xf0) == 0xe0) {
        uint32_t lo = ((uint32_t)(raw[i] & 0x0f) << 12) |
                      ((uint32_t)(raw[i + 1] & 0x3f) << 6) | (raw[i + 2] & 0x3f);
        if (lo >= 0xdc00 && lo <= 0xdfff) {
          cp = 0x10000 + ((cp - 0xd800) << 10) + (lo - 0xdc00);
          i += 3; units++;
        }
      }
    }
    if (cp == 0) cp = 0xfffd;
    char enc[4]; int en = utf8_encode(enc, cp);
    if (out + (size_t)en + 1 > cap) break;
    memcpy(buf + out, enc, (size_t)en); out += (size_t)en;
  }
  buf[out] = 0;
  free(raw);
  return 1;
}
static int dex_type_desc(DexInfo *d, uint32_t type_idx, char *buf, size_t cap) {
  if (!d || type_idx >= d->type_ids_size) return 0;
  uint32_t sidx;
  if (!rd_u32(d->begin + d->type_ids_off + (uint64_t)type_idx * 4, &sidx)) return 0;
  return dex_string(d, sidx, buf, cap);
}
static int dex_field(DexInfo *d, uint32_t idx, char *decl, size_t dcap,
                     char *type, size_t tcap, char *name, size_t ncap) {
  if (!d || idx >= d->field_ids_size) return 0;
  unsigned char e[8];
  if (!read_full(d->begin + d->field_ids_off + (uint64_t)idx * 8, e, 8)) return 0;
  uint16_t class_idx, type_idx;
  memcpy(&class_idx, e, 2); memcpy(&type_idx, e + 2, 2);
  uint32_t name_idx = buf_u32(e, 4);
  if (decl && !dex_type_desc(d, class_idx, decl, dcap)) decl[0] = 0;
  if (type && !dex_type_desc(d, type_idx, type, tcap)) type[0] = 0;
  if (name && !dex_string(d, name_idx, name, ncap)) name[0] = 0;
  return 1;
}
static int __attribute__((unused)) dex_method(DexInfo *d, uint32_t idx, char *decl, size_t dcap,
                      char *name, size_t ncap) {
  if (!d || idx >= d->method_ids_size) return 0;
  unsigned char e[8];
  if (!read_full(d->begin + d->method_ids_off + (uint64_t)idx * 8, e, 8)) return 0;
  uint16_t class_idx;
  memcpy(&class_idx, e, 2);
  uint32_t name_idx = buf_u32(e, 4);
  if (decl && !dex_type_desc(d, class_idx, decl, dcap)) decl[0] = 0;
  if (name && !dex_string(d, name_idx, name, ncap)) name[0] = 0;
  return 1;
}
typedef struct {
  uint32_t class_idx, access, super_idx, interfaces_off, source_idx,
           annotations_off, class_data_off, static_values_off;
  int found;
} DexClassDef;
static int dex_class_def(DexInfo *d, uint32_t type_idx, DexClassDef *out) {
  memset(out, 0, sizeof(*out));
  if (!d || type_idx >= d->type_ids_size || !d->class_defs_size) return 0;
  if (!d->def_by_type) {
    if (d->type_ids_size > (1u << 21)) return 0;
    d->def_by_type = (int32_t *)malloc(sizeof(int32_t) * d->type_ids_size);
    if (!d->def_by_type) return 0;
    for (uint32_t i = 0; i < d->type_ids_size; i++) d->def_by_type[i] = -1;
    /* read class_idx of every def in chunks */
    uint32_t done = 0;
    unsigned char chunk[32 * 256];
    while (done < d->class_defs_size) {
      uint32_t batch = d->class_defs_size - done;
      if (batch > 256) batch = 256;
      if (!read_full(d->begin + d->class_defs_off + (uint64_t)done * 32,
                     chunk, batch * 32)) break;
      for (uint32_t i = 0; i < batch; i++) {
        uint32_t ci = buf_u32(chunk, (int)i * 32);
        if (ci < d->type_ids_size) d->def_by_type[ci] = (int32_t)(done + i);
      }
      done += batch;
      if (deadline_exceeded()) break;
    }
  }
  int32_t di = d->def_by_type[type_idx];
  if (di < 0) return 0;
  unsigned char e[32];
  if (!read_full(d->begin + d->class_defs_off + (uint64_t)di * 32, e, 32)) return 0;
  out->class_idx = buf_u32(e, 0); out->access = buf_u32(e, 4);
  out->super_idx = buf_u32(e, 8); out->interfaces_off = buf_u32(e, 12);
  out->source_idx = buf_u32(e, 16); out->annotations_off = buf_u32(e, 20);
  out->class_data_off = buf_u32(e, 24); out->static_values_off = buf_u32(e, 28);
  out->found = 1;
  return 1;
}
/* Descriptor -> dotted name: Ljava/lang/String; -> java.lang.String,
 * [I -> int[], [[Ljava/lang/String; -> java.lang.String[][] */
static void desc_to_dotted(const char *desc, char *buf, size_t cap) {
  if (!desc || !*desc) { if (cap) buf[0] = 0; return; }
  int dims = 0;
  const char *p = desc;
  while (*p == '[') { dims++; p++; }
  char base[512];
  if (*p == 'L' && p[1]) {
    size_t n = strlen(p + 1);
    if (n && p[1 + n - 1] == ';') n--;
    if (n >= sizeof(base)) n = sizeof(base) - 1;
    memcpy(base, p + 1, n); base[n] = 0;
    for (size_t i = 0; i < n; i++) if (base[i] == '/') base[i] = '.';
  } else {
    const char *prim = NULL;
    switch (*p) {
      case 'Z': prim = "boolean"; break; case 'B': prim = "byte"; break;
      case 'C': prim = "char"; break;    case 'S': prim = "short"; break;
      case 'I': prim = "int"; break;     case 'J': prim = "long"; break;
      case 'F': prim = "float"; break;   case 'D': prim = "double"; break;
      case 'V': prim = "void"; break;
      default: prim = desc; break;
    }
    snprintf(base, sizeof(base), "%s", prim);
  }
  snprintf(buf, cap, "%s", base);
  for (int i = 0; i < dims; i++) {
    size_t L = strlen(buf);
    if (L + 3 < cap) memcpy(buf + L, "[]", 3);
  }
}
static int desc_looks_valid(const char *d) {
  if (!d || !*d) return 0;
  const char *p = d;
  while (*p == '[') p++;
  if (*p == 'L') {
    size_t n = strlen(p);
    if (n < 3 || p[n - 1] != ';') return 0;
    for (size_t i = 1; i + 1 < n; i++)
      if (!(isalnum((unsigned char)p[i]) || p[i] == '/' || p[i] == '$' ||
            p[i] == '_' || p[i] == '-' || (unsigned char)p[i] >= 0x80)) return 0;
    return 1;
  }
  return p[1] == 0 && strchr("ZBCSIJFDV", *p) != NULL;
}
static int name_matches(const char *class_dotted, const char *class_desc,
                        const char *query) {
  if (!query || !*query) return 0;
  if (class_dotted && contains_ci(class_dotted, query)) return 1;
  if (class_desc && contains_ci(class_desc, query)) return 1;
  /* query given as dotted, class known only by descriptor, or vice versa */
  char buf[512];
  if (query[0] == 'L' || query[0] == '[') {
    desc_to_dotted(query, buf, sizeof(buf));
    if (class_dotted && strcmp(class_dotted, buf) == 0) return 1;
  }
  return 0;
}

/* ------------------------------------------------------------------ */
/* Class / field model                                                 */
/* ------------------------------------------------------------------ */
typedef struct {
  char name[128];
  char type[256];      /* descriptor */
  char decl_desc[256];
  uint32_t offset, access, dex_idx;
  uint64_t decl_class;
  int is_static;
} FieldInfo;
typedef struct ClassInfo {
  uint64_t addr;
  int valid;
  char name[512];      /* dotted */
  char desc[512];      /* descriptor, may be empty for runtime classes */
  uint64_t super_addr, component_addr, loader_addr, dex_cache_addr;
  uint64_t ifields_ptr, methods_ptr;
  uint32_t access, class_flags, class_size, object_size, status;
  uint32_t dex_type_idx, dex_def_idx, num_ref_i, num_ref_s, primitive;
  DexInfo *dex;
  char dex_location[512];
  FieldInfo *fields;   /* declared fields (instance + static as found) */
  int nfields, fields_loaded;
  struct ClassInfo *next;
} ClassInfo;
#define CLASS_HASH_SIZE 16384
static ClassInfo *g_class_hash[CLASS_HASH_SIZE];

/* v1.6 cached WMG (see cheap_wmg_candidates); cleared whenever
 * caches reset (pid/starttime/profile change), kept across batch
 * sub-requests which share the envelope profile. */
static uint64_t g_cached_wmg;
static int g_cached_wmg_pid;
static long long g_cached_wmg_starttime;
static void reset_caches(void) {
  g_cached_wmg = 0;
  g_cached_wmg_pid = 0;
  g_cached_wmg_starttime = 0;
  for (int i = 0; i < CLASS_HASH_SIZE; i++) {
    ClassInfo *c = g_class_hash[i];
    while (c) { ClassInfo *n = c->next; free(c->fields); free(c); c = n; }
    g_class_hash[i] = NULL;
  }
  for (int i = 0; i < DEX_HASH_SIZE; i++) {
    DexInfo *d = g_dex_hash[i];
    while (d) { DexInfo *n = d->next; free(d->def_by_type); free(d); d = n; }
    g_dex_hash[i] = NULL;
  }
}
/* Read a java.lang.String object with explicit layout offsets.
 * Returns malloc'd UTF-8 (caller frees) or NULL.  Cap is in bytes. */
static char *read_string_at(uint64_t addr, int count_off, int data_off,
                            size_t cap, int *len_chars, int *coder_out) {
  if (!addr) return NULL;
  uint32_t packed;
  if (!rd_u32(addr + (uint64_t)count_off, &packed)) return NULL;
  uint32_t count = packed >> 1;
  int coder = (int)(packed & 1);
  if (count > (1u << 21)) return NULL;
  if (len_chars) *len_chars = (int)count;
  if (coder_out) *coder_out = coder;
  size_t want = count;
  if (want > cap) want = cap;
  char *out = (char *)malloc(want * 4 + 1);
  if (!out) return NULL;
  size_t olen = 0;
  if (coder == 0) { /* Latin-1 */
    unsigned char *raw = (unsigned char *)malloc(want ? want : 1);
    if (!raw) { free(out); return NULL; }
    ssize_t got = want ? read_mem(addr + (uint64_t)data_off, raw, want) : 0;
    if (got < 0) got = 0;
    for (ssize_t i = 0; i < got; i++) {
      char enc[4]; int en = utf8_encode(enc, raw[i]);
      memcpy(out + olen, enc, (size_t)en); olen += (size_t)en;
    }
    free(raw);
  } else { /* UTF-16LE */
    unsigned char *raw = (unsigned char *)malloc(want ? want * 2 : 2);
    if (!raw) { free(out); return NULL; }
    ssize_t got = want ? read_mem(addr + (uint64_t)data_off, raw, want * 2) : 0;
    if (got < 0) got = 0;
    size_t units = (size_t)got / 2;
    for (size_t i = 0; i < units; i++) {
      uint32_t cp = raw[i * 2] | ((uint32_t)raw[i * 2 + 1] << 8);
      if (cp >= 0xd800 && cp <= 0xdbff && i + 1 < units) {
        uint32_t lo = raw[(i + 1) * 2] | ((uint32_t)raw[(i + 1) * 2 + 1] << 8);
        if (lo >= 0xdc00 && lo <= 0xdfff) {
          cp = 0x10000 + ((cp - 0xd800) << 10) + (lo - 0xdc00);
          i++;
        }
      }
      if (cp == 0) cp = 0xfffd;
      char enc[4]; int en = utf8_encode(enc, cp);
      memcpy(out + olen, enc, (size_t)en); olen += (size_t)en;
    }
    free(raw);
  }
  out[olen] = 0;
  return out;
}
static char *read_string_obj(uint64_t addr, size_t cap, int *len_chars) {
  return read_string_at(addr, G.prof.string_count_off, G.prof.string_data_off,
                        cap, len_chars, NULL);
}
/* Resolve a DexCache object to its DexFile; fills location if non-NULL. */
static DexInfo *dex_from_cache(uint64_t cache_addr, char *loc, size_t loccap) {
  if (!cache_addr) return NULL;
  if (loc && loccap) {
    loc[0] = 0;
    uint64_t loc_ref;
    if (rd_ref(cache_addr + (uint64_t)G.prof.dexcache_location_off, &loc_ref) && loc_ref) {
      char *s = read_string_obj(loc_ref, loccap - 1, NULL);
      if (s) { snprintf(loc, loccap, "%s", s); free(s); }
    }
  }
  uint64_t dexfile;
  if (!rd_ptr64(cache_addr + (uint64_t)G.prof.dexcache_dexfile_off, &dexfile) || !dexfile)
    return NULL;
  uint64_t begin; uint32_t size = 0;
  if (!rd_ptr64(dexfile + (uint64_t)G.prof.dexfile_begin_off, &begin) || !begin)
    return NULL;
  rd_u32(dexfile + (uint64_t)G.prof.dexfile_size_off, &size);
  return load_dex(begin, size);
}
static ClassInfo *load_class_depth(uint64_t addr, int depth);
static ClassInfo *load_class(uint64_t addr) { return load_class_depth(addr, 0); }
static ClassInfo *load_class_depth(uint64_t addr, int depth) {
  addr = untag(addr);
  if (!addr || (addr & 3)) return NULL;
  unsigned h = (unsigned)((addr >> 3) & (CLASS_HASH_SIZE - 1));
  for (ClassInfo *c = g_class_hash[h]; c; c = c->next)
    if (c->addr == addr) return c->valid ? c : NULL;
  ClassInfo *ci = (ClassInfo *)calloc(1, sizeof(ClassInfo));
  if (!ci) return NULL;
  ci->addr = addr;
  ci->next = g_class_hash[h];
  g_class_hash[h] = ci; /* inserted early: breaks meta-class recursion */
  unsigned char b[192];
  memset(b, 0, sizeof(b));
  ssize_t got = read_mem(addr, b, sizeof(b));
  if (got < 64) return NULL;
  Profile *p = &G.prof;
  ci->loader_addr = buf_ref(b, p->class_loader_off);
  ci->component_addr = buf_ref(b, p->class_component_off);
  ci->dex_cache_addr = buf_ref(b, p->class_dex_cache_off);
  ci->super_addr = buf_ref(b, p->class_super_off);
  ci->ifields_ptr = untag(buf_u64(b, p->class_ifields_off));
  ci->methods_ptr = untag(buf_u64(b, p->class_methods_off));
  ci->access = buf_u32(b, p->class_access_off);
  ci->class_flags = buf_u32(b, p->class_flags_off);
  ci->class_size = buf_u32(b, p->class_size_off);
  ci->dex_def_idx = buf_u32(b, p->class_dex_def_off);
  ci->dex_type_idx = buf_u32(b, p->class_dex_type_off);
  ci->num_ref_i = buf_u32(b, p->class_num_ref_i_off);
  ci->num_ref_s = buf_u32(b, p->class_num_ref_s_off);
  ci->object_size = buf_u32(b, p->class_object_size_off);
  ci->primitive = buf_u32(b, p->class_primitive_off);
  ci->status = buf_u32(b, p->class_status_off);
  /* Name: dex type table first (authoritative), name_ string fallback
   * (array / primitive / runtime-generated classes). */
  ci->dex = dex_from_cache(ci->dex_cache_addr, ci->dex_location,
                           sizeof(ci->dex_location));
  if (ci->dex && ci->dex_type_idx != 0xffffu && ci->dex_type_idx < ci->dex->type_ids_size) {
    char desc[512];
    if (dex_type_desc(ci->dex, ci->dex_type_idx, desc, sizeof(desc)) &&
        desc_looks_valid(desc)) {
      snprintf(ci->desc, sizeof(ci->desc), "%s", desc);
      desc_to_dotted(desc, ci->name, sizeof(ci->name));
    }
  }
  if (!ci->name[0]) {
    uint64_t name_ref = buf_ref(b, p->class_name_off);
    if (name_ref) {
      char *s = read_string_obj(name_ref, 500, NULL);
      if (s && *s) {
        if (desc_looks_valid(s)) {
          snprintf(ci->desc, sizeof(ci->desc), "%s", s);
          desc_to_dotted(s, ci->name, sizeof(ci->name));
        } else {
          snprintf(ci->name, sizeof(ci->name), "%s", s);
        }
      }
      free(s);
    }
  }
  if (!ci->name[0] && ci->component_addr && depth < 4) {
    ClassInfo *comp = load_class_depth(ci->component_addr, depth + 1);
    if (comp && comp->name[0]) {
      snprintf(ci->name, sizeof(ci->name), "%s[]", comp->name);
      if (comp->desc[0]) snprintf(ci->desc, sizeof(ci->desc), "[%s", comp->desc);
    }
  }
  /* Plausibility gate: this is what separates a real klass pointer from
   * a random heap word during scans. */
  int ok = ci->name[0] != 0;
  if (ci->object_size > (16u << 20)) ok = 0;
  if (ci->class_size && (ci->class_size < 64 || ci->class_size > 65536)) ok = 0;
  if (ci->num_ref_i > 4096 || ci->num_ref_s > 4096) ok = 0;
  if (ci->access & ~0x0007ffffu) ok = 0;
  if (ci->super_addr && !addr_readable(ci->super_addr)) ok = 0;
  if (depth == 0) {
    /* meta-class check: klass of a Class object is java.lang.Class
     * (itself for java.lang.Class).  Only enforced when resolvable, so
     * a partially-calibrated profile degrades instead of failing. */
    uint64_t meta = buf_ref(b, p->klass_off);
    if (meta && meta != addr) {
      ClassInfo *mc = load_class_depth(meta, depth + 1);
      if (mc && mc->name[0] && strcmp(mc->name, "java.lang.Class") != 0) ok = 0;
    }
  }
  ci->valid = ok;
  if (!ok) {
    /* Do not cache failures: a torn read during GC must not poison
     * this class for the rest of the scan. */
    ClassInfo **pp = &g_class_hash[h];
    while (*pp && *pp != ci) pp = &(*pp)->next;
    if (*pp == ci) *pp = ci->next;
    free(ci);
    return NULL;
  }
  return ci;
}
static ClassInfo *obj_class(uint64_t addr) {
  uint64_t klass;
  if (!addr || !rd_ref(addr + (uint64_t)G.prof.klass_off, &klass) || !klass)
    return NULL;
  return load_class(klass);
}
static uint64_t obj_klass_addr(uint64_t addr) {
  uint64_t k = 0;
  rd_ref(addr + (uint64_t)G.prof.klass_off, &k);
  return k;
}
/* Declared fields of one class (instance + static descriptors as stored
 * in the ifields array and, if calibration found one, the sfields array). */
static void load_fields(ClassInfo *ci) {
  if (!ci || ci->fields_loaded) return;
  ci->fields_loaded = 1;
  uint64_t arrays[2] = {ci->ifields_ptr, 0};
  if (G.prof.class_sfields_off >= 0) {
    unsigned char b[192];
    if (read_mem(ci->addr, b, sizeof(b)) >= G.prof.class_sfields_off + 8)
      arrays[1] = untag(buf_u64(b, G.prof.class_sfields_off));
  }
  int cap = 0;
  for (int a = 0; a < 2; a++) {
    uint64_t arr = arrays[a];
    if (!arr) continue;
    if (a == 1 && arr == arrays[0]) continue;
    uint32_t len;
    if (!rd_u32(arr, &len) || len > 8192) continue;
    uint64_t data = arr + (uint64_t)G.prof.artfield_array_data_off;
    size_t bytes = (size_t)len * (size_t)G.prof.artfield_size;
    unsigned char *raw = (unsigned char *)malloc(bytes ? bytes : 1);
    if (!raw) continue;
    ssize_t got = read_mem(data, raw, bytes);
    if (got < (ssize_t)bytes) { free(raw); continue; }
    for (uint32_t i = 0; i < len; i++) {
      const unsigned char *e = raw + (size_t)i * (size_t)G.prof.artfield_size;
      FieldInfo fi;
      memset(&fi, 0, sizeof(fi));
      fi.decl_class = buf_ref(e, G.prof.artfield_decl_off);
      fi.access = buf_u32(e, G.prof.artfield_access_off);
      fi.dex_idx = buf_u32(e, G.prof.artfield_dex_idx_off);
      fi.offset = buf_u32(e, G.prof.artfield_offset_off);
      fi.is_static = (fi.access & 0x0008) != 0;
      if (fi.offset > (16u << 20)) continue;
      if (ci->dex)
        dex_field(ci->dex, fi.dex_idx, fi.decl_desc, sizeof(fi.decl_desc),
                  fi.type, sizeof(fi.type), fi.name, sizeof(fi.name));
      if (!fi.name[0]) snprintf(fi.name, sizeof(fi.name), "field_%u", fi.dex_idx);
      if (!fi.type[0]) snprintf(fi.type, sizeof(fi.type), "Ljava/lang/Object;");
      /* de-duplicate (same descriptor seen via both arrays) */
      int dup = 0;
      for (int j = 0; j < ci->nfields; j++)
        if (ci->fields[j].dex_idx == fi.dex_idx &&
            ci->fields[j].offset == fi.offset &&
            ci->fields[j].is_static == fi.is_static) dup = 1;
      if (dup) continue;
      if (ci->nfields >= cap) {
        cap = cap ? cap * 2 : 32;
        FieldInfo *nf = (FieldInfo *)realloc(ci->fields, sizeof(FieldInfo) * (size_t)cap);
        if (!nf) break;
        ci->fields = nf;
      }
      ci->fields[ci->nfields++] = fi;
    }
    free(raw);
  }
}
/* Hierarchy walk, subclass first.  Returns count written to out[]. */
static int hierarchy(ClassInfo *ci, ClassInfo **out, int max) {
  int n = 0;
  uint64_t seen[64];
  while (ci && n < max && n < 64) {
    for (int i = 0; i < n; i++) if (seen[i] == ci->addr) return n;
    seen[n] = ci->addr;
    out[n++] = ci;
    if (!ci->super_addr) break;
    ci = load_class(ci->super_addr);
  }
  return n;
}
static int class_is(ClassInfo *ci, const char *dotted) {
  return ci && ci->name[0] && strcmp(ci->name, dotted) == 0;
}
static int class_is_subclass_of(ClassInfo *ci, const char *dotted) {
  ClassInfo *chain[64];
  int n = hierarchy(ci, chain, 64);
  for (int i = 0; i < n; i++) if (class_is(chain[i], dotted)) return 1;
  return 0;
}
static int find_field(ClassInfo *ci, const char *name, FieldInfo *out) {
  ClassInfo *chain[64];
  int n = hierarchy(ci, chain, 64);
  for (int i = 0; i < n; i++) {
    load_fields(chain[i]);
    for (int j = 0; j < chain[i]->nfields; j++) {
      FieldInfo *f = &chain[i]->fields[j];
      if (!f->is_static && strcmp(f->name, name) == 0) {
        if (out) *out = *f;
        return 1;
      }
    }
  }
  return 0;
}
static int get_ref_field(uint64_t obj, ClassInfo *ci, const char *name, uint64_t *out) {
  FieldInfo f;
  if (!find_field(ci, name, &f)) return 0;
  return rd_ref(obj + f.offset, out);
}
static int get_int_field(uint64_t obj, ClassInfo *ci, const char *name, int32_t *out) {
  FieldInfo f;
  if (!find_field(ci, name, &f)) return 0;
  return rd_i32(obj + f.offset, out);
}
static int __attribute__((unused)) get_long_field(uint64_t obj, ClassInfo *ci, const char *name, int64_t *out) {
  FieldInfo f;
  uint64_t v;
  if (!find_field(ci, name, &f)) return 0;
  if (!rd_u64(obj + f.offset, &v)) return 0;
  *out = (int64_t)v;
  return 1;
}
static int get_float_field(uint64_t obj, ClassInfo *ci, const char *name,
                           float *out) {
  FieldInfo f;
  if (!find_field(ci, name, &f)) return 0;
  if (f.type[0] != 'F') return 0;
  return read_full(obj + f.offset, out, 4);
}
static int array_length(uint64_t arr, int32_t *out) {
  return rd_i32(arr + (uint64_t)G.prof.array_length_off, out);
}
static int array_ref_at(uint64_t arr, int idx, uint64_t *out) {
  return rd_ref(arr + (uint64_t)G.prof.array_data_off + (uint64_t)idx * 4, out);
}
static int is_array_class(ClassInfo *ci) {
  return ci && (ci->desc[0] == '[' || ends_with(ci->name, "[]"));
}
static int is_string_class(ClassInfo *ci) { return class_is(ci, "java.lang.String"); }

/* ------------------------------------------------------------------ */
/* Object serialization (bounded, cycle-aware, masking)                */
/* ------------------------------------------------------------------ */
typedef struct {
  int depth;          /* remaining recursion depth */
  int max_fields;
  int max_elements;
  long offset, limit; /* pagination for the top-level object/collection */
  int include_static;
  int sensitive;      /* mask string content in this subtree root */
  /* Optional field-name whitelist (request field_names[]): when set,
   * only these field names are emitted, at every nesting level.
   * Targeted walks (Compose LayoutNode/semantics) otherwise pay for
   * the full field fan-out of every nested object (an
   * AndroidComposeView alone has 300+ fields, and a max_fields cap
   * silently truncates the wanted fields away). Pointers borrow the
   * request JSON strings, which outlive serialization. */
  const char **field_names;
  int n_field_names;
  uint64_t path[64];
  int path_len;
} SerOpts;
static int ser_field_allowed(SerOpts *o, const char *name) {
  if (!o->field_names || o->n_field_names <= 0) return 1;
  for (int i = 0; i < o->n_field_names; i++)
    if (strcmp(o->field_names[i], name) == 0) return 1;
  return 0;
}
static void serialize_value(StrBuf *b, uint64_t addr, SerOpts *o);
static void emit_obj_head(StrBuf *b, uint64_t addr, ClassInfo *ci, const char *kind) {
  sb_add(b, "{\"ref\":");
  emit_ref(b, addr);
  sb_add(b, ",\"addr\":"); sb_addr(b, addr);
  sb_add(b, ",\"class\":");
  if (ci && ci->name[0]) sb_json_str(b, ci->name); else sb_add(b, "null");
  sb_addf(b, ",\"kind\":\"%s\"", kind);
}
static int ser_in_path(SerOpts *o, uint64_t addr) {
  for (int i = 0; i < o->path_len; i++) if (o->path[i] == addr) return 1;
  return 0;
}
static void emit_double(StrBuf *b, double v) {
  if (isnan(v)) sb_add(b, "\"NaN\"");
  else if (isinf(v)) sb_add(b, v > 0 ? "\"Infinity\"" : "\"-Infinity\"");
  else sb_addf(b, "%.17g", v);
}
static void emit_long(StrBuf *b, int64_t v) {
  if (v >= -9007199254740991LL && v <= 9007199254740991LL)
    sb_addf(b, "%" PRId64, v);
  else
    sb_addf(b, "\"%" PRId64 "\"", v);
}
/* Primitive field/element value by descriptor.  base+off is the slot. */
static void emit_primitive(StrBuf *b, uint64_t slot, const char *type) {
  unsigned char raw[8] = {0};
  switch (type[0]) {
    case 'Z': { uint32_t v = 0; rd_u32(slot, &v); sb_add(b, (v & 0xff) ? "true" : "false"); return; }
    case 'B': { int32_t v = 0; rd_i32(slot, &v); sb_addf(b, "%d", (int)(int8_t)v); return; }
    case 'C': {
      uint32_t v = 0; rd_u32(slot, &v);
      char enc[8]; int en = utf8_encode(enc, v & 0xffff); enc[en] = 0;
      sb_json_str(b, enc); return;
    }
    case 'S': { int32_t v = 0; rd_i32(slot, &v); sb_addf(b, "%d", (int)(int16_t)v); return; }
    case 'I': { int32_t v = 0; rd_i32(slot, &v); sb_addf(b, "%d", v); return; }
    case 'J': { uint64_t v = 0; rd_u64(slot, &v); emit_long(b, (int64_t)v); return; }
    case 'F': { float v = 0; read_full(slot, &v, 4); emit_double(b, v); return; }
    case 'D': { double v = 0; read_full(slot, &v, 8); emit_double(b, v); return; }
    default: (void)raw; sb_add(b, "null"); return;
  }
}
static int type_is_ref(const char *t) { return t[0] == 'L' || t[0] == '['; }
static int prim_size(const char *t) {
  switch (t[0]) {
    case 'Z': case 'B': return 1;
    case 'C': case 'S': return 2;
    case 'J': case 'D': return 8;
    default: return 4;
  }
}
/* CharSequence text without invoking code: String directly; Spannable /
 * StringBuilder etc. via their backing char[]/String fields. */
static char *charseq_text(uint64_t addr, ClassInfo *ci, size_t cap, int *len_out) {
  if (is_string_class(ci)) return read_string_obj(addr, cap, len_out);
  uint64_t inner = 0;
  const char *names[] = {"mText", "text", "value", "mString", NULL};
  for (int i = 0; names[i]; i++) {
    if (get_ref_field(addr, ci, names[i], &inner) && inner) {
      ClassInfo *ic = obj_class(inner);
      if (ic && is_string_class(ic)) return read_string_obj(inner, cap, len_out);
      if (ic && is_array_class(ic)) {
        /* char[] / byte[] backing (StringBuilder, SpannableStringBuilder) */
        int32_t count = -1, alen = 0;
        get_int_field(addr, ci, "count", &count);
        if (count < 0) get_int_field(addr, ci, "mLength", &count);
        array_length(inner, &alen);
        if (count < 0 || count > alen) count = alen;
        if (count < 0) count = 0;
        if ((size_t)count > cap) count = (int32_t)cap;
        if (len_out) *len_out = count;
        int is_char = strstr(ci->name, "StringBuilder") || strstr(ci->name, "StringBuffer") ||
                      (ic->desc[0] == '[' && ic->desc[1] == 'C');
        char *out = (char *)malloc((size_t)count * 4 + 1);
        if (!out) return NULL;
        size_t olen = 0;
        uint64_t data = inner + (uint64_t)G.prof.array_data_off;
        if (is_char) {
          for (int32_t i = 0; i < count; i++) {
            uint16_t u = 0;
            read_full(data + (uint64_t)i * 2, &u, 2);
            char enc[4]; int en = utf8_encode(enc, u ? u : 0xfffd);
            memcpy(out + olen, enc, (size_t)en); olen += (size_t)en;
          }
        } else {
          for (int32_t i = 0; i < count; i++) {
            unsigned char u = 0;
            read_full(data + (uint64_t)i, &u, 1);
            char enc[4]; int en = utf8_encode(enc, u);
            memcpy(out + olen, enc, (size_t)en); olen += (size_t)en;
          }
        }
        out[olen] = 0;
        return out;
      }
    }
  }
  return NULL;
}
static int is_charseq(ClassInfo *ci) {
  return class_is_subclass_of(ci, "java.lang.CharSequence") ||
         class_is(ci, "java.lang.String") ||
         contains_ci(ci ? ci->name : "", "Spannable") ||
         contains_ci(ci ? ci->name : "", "StringBuilder");
}
/* ---- collections -------------------------------------------------- */
enum {
  COL_NONE = 0, COL_ARRAY, COL_LIST_ARRAY, COL_LINKED, COL_MAP_HASH,
  COL_SET_HASH, COL_TREEMAP, COL_SPARSE, COL_DEQUE, COL_PQUEUE,
  COL_WRAPPER, COL_SINGLETON, COL_EMPTY
};
static int coll_kind(ClassInfo *ci) {
  if (!ci) return COL_NONE;
  if (is_array_class(ci)) return COL_ARRAY;
  const char *n = ci->name;
  if (class_is_subclass_of(ci, "java.util.ArrayList") ||
      class_is_subclass_of(ci, "java.util.Vector") ||
      ends_with(n, "CopyOnWriteArrayList") || ends_with(n, "Arrays$ArrayList"))
    return COL_LIST_ARRAY;
  if (class_is_subclass_of(ci, "java.util.LinkedList")) return COL_LINKED;
  if (class_is_subclass_of(ci, "java.util.HashMap") ||
      ends_with(n, "ConcurrentHashMap") || ends_with(n, "WeakHashMap") ||
      ends_with(n, "IdentityHashMap") || ends_with(n, "ArrayMap"))
    return COL_MAP_HASH;
  if (class_is_subclass_of(ci, "java.util.HashSet") ||
      ends_with(n, "CopyOnWriteArraySet")) return COL_SET_HASH;
  if (ends_with(n, "TreeMap")) return COL_TREEMAP;
  if (ends_with(n, "TreeSet")) return COL_WRAPPER; /* wraps a TreeMap in m */
  if (strstr(n, "SparseArray") || strstr(n, "SparseBooleanArray") ||
      strstr(n, "SparseIntArray") || strstr(n, "SparseLongArray"))
    return COL_SPARSE;
  if (ends_with(n, "ArrayDeque")) return COL_DEQUE;
  if (ends_with(n, "PriorityQueue")) return COL_PQUEUE;
  if (strstr(n, "Unmodifiable") || strstr(n, "Synchronized") ||
      strstr(n, "Checked") || ends_with(n, "SubList") ||
      ends_with(n, "RandomAccessSubList"))
    return COL_WRAPPER;
  if (ends_with(n, "SingletonList") || ends_with(n, "SingletonMap") ||
      ends_with(n, "SingletonSet")) return COL_SINGLETON;
  if (ends_with(n, "EmptyList") || ends_with(n, "EmptyMap") ||
      ends_with(n, "EmptySet")) return COL_EMPTY;
  return COL_NONE;
}
static uint64_t coll_unwrap(uint64_t addr, ClassInfo *ci) {
  const char *names[] = {"list", "c", "m", "map", "set", "collection",
                         "this$0", NULL};
  for (int i = 0; names[i]; i++) {
    uint64_t inner = 0;
    if (get_ref_field(addr, ci, names[i], &inner) && inner && inner != addr) {
      ClassInfo *ic = obj_class(inner);
      if (ic && coll_kind(ic) != COL_NONE) return inner;
    }
  }
  return 0;
}
static long coll_size(uint64_t addr, ClassInfo *ci, int kind) {
  int32_t v;
  switch (kind) {
    case COL_ARRAY: return array_length(addr, &v) ? v : -1;
    case COL_EMPTY: return 0;
    case COL_SINGLETON: return 1;
    case COL_LIST_ARRAY:
      if (get_int_field(addr, ci, "size", &v)) return v;
      if (get_int_field(addr, ci, "elementCount", &v)) return v;
      if (get_int_field(addr, ci, "mSize", &v)) return v;
      { uint64_t a = 0;
        const char *names[] = {"elementData", "array", "a", NULL};
        for (int i = 0; names[i]; i++)
          if (get_ref_field(addr, ci, names[i], &a) && a)
            return array_length(a, &v) ? v : -1;
      }
      return -1;
    case COL_LINKED:
    case COL_MAP_HASH:
    case COL_TREEMAP:
    case COL_PQUEUE:
      if (get_int_field(addr, ci, "size", &v)) return v;
      if (get_int_field(addr, ci, "mSize", &v)) return v;
      return -1;
    case COL_SET_HASH: {
      uint64_t m = 0;
      if (get_ref_field(addr, ci, "map", &m) && m) {
        ClassInfo *mc = obj_class(m);
        if (mc) return coll_size(m, mc, coll_kind(mc));
      }
      return -1;
    }
    case COL_SPARSE:
      if (get_int_field(addr, ci, "mSize", &v)) return v;
      return -1;
    case COL_DEQUE: {
      int32_t head = 0, tail = 0;
      uint64_t el = 0;
      if (get_ref_field(addr, ci, "elements", &el) && el &&
          get_int_field(addr, ci, "head", &head) &&
          get_int_field(addr, ci, "tail", &tail)) {
        int32_t cap = 0; array_length(el, &cap);
        if (cap > 0) return (tail - head) & (cap - 1);
      }
      return -1;
    }
    case COL_WRAPPER: {
      uint64_t inner = coll_unwrap(addr, ci);
      if (inner) {
        ClassInfo *ic = obj_class(inner);
        if (ic) return coll_size(inner, ic, coll_kind(ic));
      }
      if (get_int_field(addr, ci, "size", &v)) return v;
      return -1;
    }
    default: return -1;
  }
}
/* Collect element/entry addresses for [offset, offset+limit).
 * For maps the addresses are entry nodes; for SparseArray they are the
 * values (keys are reported separately by the caller when needed). */
static int coll_elements(uint64_t addr, ClassInfo *ci, int kind,
                         long offset, long limit,
                         uint64_t **out, long *total_out) {
  *out = NULL;
  if (total_out) *total_out = coll_size(addr, ci, kind);
  if (limit <= 0) return 0;
  uint64_t *arr = (uint64_t *)calloc((size_t)limit, sizeof(uint64_t));
  if (!arr) return 0;
  int n = 0;
  long seen = 0;
  if (kind == COL_ARRAY) {
    int32_t len = 0; array_length(addr, &len);
    for (long i = offset; i < len && n < limit; i++) {
      uint64_t e = 0; array_ref_at(addr, (int)i, &e);
      arr[n++] = e;
    }
  } else if (kind == COL_LIST_ARRAY || kind == COL_PQUEUE) {
    uint64_t data = 0;
    const char *names[] = {"elementData", "array", "a", "queue", NULL};
    for (int i = 0; names[i] && !data; i++) get_ref_field(addr, ci, names[i], &data);
    long size = coll_size(addr, ci, kind);
    if (data && size >= 0)
      for (long i = offset; i < size && n < limit; i++) {
        uint64_t e = 0; array_ref_at(data, (int)i, &e);
        arr[n++] = e;
      }
  } else if (kind == COL_LINKED) {
    uint64_t node = 0;
    get_ref_field(addr, ci, "first", &node);
    long guard = 0;
    while (node && n < limit && guard++ < 1000000 && !deadline_exceeded()) {
      ClassInfo *nc = obj_class(node);
      if (!nc) break;
      if (seen >= offset) {
        uint64_t item = 0;
        get_ref_field(node, nc, "item", &item);
        arr[n++] = item;
      }
      seen++;
      uint64_t next = 0;
      if (!get_ref_field(node, nc, "next", &next) || next == node) break;
      node = next;
    }
  } else if (kind == COL_MAP_HASH || kind == COL_SET_HASH) {
    uint64_t map = addr;
    ClassInfo *mc = ci;
    if (kind == COL_SET_HASH) {
      uint64_t m = 0;
      if (get_ref_field(addr, ci, "map", &m) && m) {
        map = m; mc = obj_class(m);
        if (!mc) { free(arr); return 0; }
      }
    }
    uint64_t table = 0;
    const char *tnames[] = {"table", "mTable", "elementData", NULL};
    for (int i = 0; tnames[i] && !table; i++) get_ref_field(map, mc, tnames[i], &table);
    int32_t tlen = 0;
    if (table && array_length(table, &tlen) && tlen > 0 && tlen < (1 << 24)) {
      for (int32_t i = 0; i < tlen && n < limit && !deadline_exceeded(); i++) {
        uint64_t node = 0; array_ref_at(table, i, &node);
        long chain = 0;
        while (node && n < limit && chain++ < 100000) {
          if (seen >= offset) arr[n++] = node;
          seen++;
          ClassInfo *nc = obj_class(node);
          if (!nc) break;
          uint64_t next = 0;
          if (!get_ref_field(node, nc, "next", &next) || next == node) break;
          node = next;
        }
      }
    }
  } else if (kind == COL_TREEMAP) {
    uint64_t root = 0;
    get_ref_field(addr, ci, "root", &root);
    /* iterative in-order traversal */
    uint64_t stack[256]; int sp = 0;
    uint64_t cur = root;
    long guard = 0;
    while ((cur || sp > 0) && n < limit && guard++ < 1000000 &&
           !deadline_exceeded()) {
      while (cur && sp < 256) {
        stack[sp++] = cur;
        ClassInfo *cc = obj_class(cur);
        uint64_t left = 0;
        if (!cc || !get_ref_field(cur, cc, "left", &left)) break;
        cur = left;
      }
      if (sp == 0) break;
      cur = stack[--sp];
      if (seen >= offset) arr[n++] = cur;
      seen++;
      ClassInfo *cc = obj_class(cur);
      uint64_t right = 0;
      cur = (cc && get_ref_field(cur, cc, "right", &right)) ? right : 0;
    }
  } else if (kind == COL_SPARSE) {
    uint64_t values = 0;
    get_ref_field(addr, ci, "mValues", &values);
    long size = coll_size(addr, ci, kind);
    if (values && size >= 0) {
      ClassInfo *vc = obj_class(values);
      if (vc && is_array_class(vc) && vc->desc[1] && vc->desc[1] != 'L' &&
          vc->desc[1] != '[') {
        /* primitive sparse array: caller serializes via fields */
        free(arr);
        return 0;
      }
      for (long i = offset; i < size && n < limit; i++) {
        uint64_t e = 0; array_ref_at(values, (int)i, &e);
        arr[n++] = e;
      }
    }
  } else if (kind == COL_DEQUE) {
    uint64_t el = 0; int32_t head = 0, cap = 0;
    get_ref_field(addr, ci, "elements", &el);
    get_int_field(addr, ci, "head", &head);
    if (el && array_length(el, &cap) && cap > 0) {
      long size = coll_size(addr, ci, kind);
      for (long i = offset; i < size && n < limit; i++) {
        uint64_t e = 0;
        array_ref_at(el, (int)((head + i) & (cap - 1)), &e);
        arr[n++] = e;
      }
    }
  } else if (kind == COL_WRAPPER) {
    uint64_t inner = coll_unwrap(addr, ci);
    if (inner) {
      ClassInfo *ic = obj_class(inner);
      if (ic) {
        free(arr);
        return coll_elements(inner, ic, coll_kind(ic), offset, limit, out, total_out);
      }
    }
    /* SubList: parent list + offset */
    uint64_t parent = 0; int32_t poff = 0, size = 0;
    if (get_ref_field(addr, ci, "parent", &parent) && parent) {
      get_int_field(addr, ci, "offset", &poff);
      get_int_field(addr, ci, "size", &size);
      ClassInfo *pc = obj_class(parent);
      if (pc) {
        free(arr);
        int got = coll_elements(parent, pc, coll_kind(pc), poff + offset,
                                limit < size - offset ? limit : size - offset,
                                out, NULL);
        if (total_out) *total_out = size;
        return got;
      }
    }
  } else if (kind == COL_SINGLETON) {
    if (offset == 0 && limit > 0) {
      uint64_t e = 0;
      const char *names[] = {"element", "k", NULL};
      for (int i = 0; names[i] && !e; i++) get_ref_field(addr, ci, names[i], &e);
      arr[n++] = e;
    }
  }
  *out = arr;
  return n;
}
static void serialize_shallow(StrBuf *b, uint64_t addr) {
  if (!addr) { sb_add(b, "null"); return; }
  ClassInfo *ci = obj_class(addr);
  emit_obj_head(b, addr, ci, "ref");
  sb_add(b, "}");
}
static void serialize_fields(StrBuf *b, uint64_t addr, ClassInfo *ci, SerOpts *o,
                             int top_level, int static_only) {
  ClassInfo *chain[64];
  int nchain = hierarchy(ci, chain, 64);
  /* count first for pagination metadata */
  long total = 0;
  for (int i = 0; i < nchain; i++) {
    load_fields(chain[i]);
    for (int j = 0; j < chain[i]->nfields; j++) {
      FieldInfo *f = &chain[i]->fields[j];
      if (!ser_field_allowed(o, f->name)) continue;
      if (static_only && !f->is_static) continue;
      if (f->is_static && !o->include_static && !static_only) continue;
      if (f->is_static && i > 0) continue; /* statics of own class only */
      total++;
    }
  }
  long offset = top_level ? o->offset : 0;
  long limit = top_level && o->limit > 0 ? o->limit : o->max_fields;
  sb_addf(b, ",\"field_count\":%ld,\"fields_offset\":%ld,\"fields\":[", total, offset);
  long idx = 0, emitted = 0;
  int truncated = 0;
  for (int i = 0; i < nchain && emitted < limit; i++) {
    for (int j = 0; j < chain[i]->nfields && emitted < limit; j++) {
      FieldInfo *f = &chain[i]->fields[j];
      if (!ser_field_allowed(o, f->name)) continue;
      if (static_only && !f->is_static) continue;
      if (f->is_static && !o->include_static && !static_only) continue;
      if (f->is_static && i > 0) continue;
      if (idx++ < offset) continue;
      if (sb_over(b) || deadline_exceeded()) { truncated = 1; break; }
      if (emitted) sb_add(b, ",");
      emitted++;
      char tname[512];
      desc_to_dotted(f->type, tname, sizeof(tname));
      sb_add(b, "{\"name\":"); sb_json_str(b, f->name);
      sb_add(b, ",\"type\":"); sb_json_str(b, tname);
      sb_add(b, ",\"type_desc\":"); sb_json_str(b, f->type);
      sb_add(b, ",\"declaring_class\":"); sb_json_str(b, chain[i]->name);
      sb_addf(b, ",\"offset\":%u,\"access\":%u,\"static\":%s,\"value\":",
              f->offset, f->access, f->is_static ? "true" : "false");
      uint64_t base = f->is_static ? chain[i]->addr : addr;
      uint64_t slot = base + f->offset;
      int sensitive = is_sensitive_name(f->name);
      if (type_is_ref(f->type)) {
        uint64_t v = 0;
        rd_ref(slot, &v);
        if (!v) sb_add(b, "null");
        else if (sensitive) {
          ClassInfo *vc = obj_class(v);
          emit_obj_head(b, v, vc, "ref");
          sb_add(b, ",\"masked\":true,\"value\":\"***\"}");
        } else if (o->depth <= 0 || !strcmp(f->name, "shadow$_klass_") || !strcmp(tname, "java.lang.Class")) serialize_shallow(b, v);
        else {
          SerOpts sub = *o;
          sub.depth = o->depth - 1;
          sub.offset = 0; sub.limit = 0;
          sub.sensitive = sensitive;
          serialize_value(b, v, &sub);
        }
      } else {
        if (sensitive) sb_add(b, "\"***\"");
        else emit_primitive(b, slot, f->type);
      }
      sb_add(b, "}");
    }
    if (truncated) break;
  }
  sb_add(b, "]");
  if (offset + emitted < total) sb_add(b, ",\"fields_truncated\":true");
}
static void serialize_value(StrBuf *b, uint64_t addr, SerOpts *o) {
  if (!addr) { sb_add(b, "null"); return; }
  if (ser_in_path(o, addr)) {
    ClassInfo *ci = obj_class(addr);
    emit_obj_head(b, addr, ci, "cycle");
    sb_add(b, ",\"cycle\":true}");
    return;
  }
  ClassInfo *ci = obj_class(addr);
  if (!ci) {
    sb_add(b, "{\"ref\":"); emit_ref(b, addr);
    sb_add(b, ",\"addr\":"); sb_addr(b, addr);
    sb_add(b, ",\"class\":null,\"kind\":\"unknown\"}");
    return;
  }
  if (o->path_len < 64) o->path[o->path_len++] = addr;
  /* String / CharSequence / Spannable */
  if (is_charseq(ci)) {
    int len = -1;
    char *text = charseq_text(addr, ci, 4096, &len);
    emit_obj_head(b, addr, ci, is_string_class(ci) ? "string" : "charsequence");
    if (len >= 0) sb_addf(b, ",\"length\":%d", len);
    sb_add(b, ",\"value\":");
    if (o->sensitive || (text && value_looks_sensitive(text))) sb_add(b, "\"***\"");
    else if (text) sb_json_str(b, text);
    else sb_add(b, "null");
    if (text && len > 0 && (int)strlen(text) < len) sb_add(b, ",\"value_truncated\":true");
    /* span count for Spannable implementations */
    uint64_t spans = 0;
    if (get_ref_field(addr, ci, "mSpans", &spans) && spans) {
      int32_t sl = 0;
      if (array_length(spans, &sl)) sb_addf(b, ",\"span_count\":%d", sl);
    }
    sb_add(b, "}");
    free(text);
    o->path_len--;
    return;
  }
  /* wrappers / Number / Boolean / Character / enum */
  {
    const char *n = ci->name;
    int wrapper = class_is_subclass_of(ci, "java.lang.Number") ||
                  class_is(ci, "java.lang.Boolean") ||
                  class_is(ci, "java.lang.Character");
    int is_enum = class_is_subclass_of(ci, "java.lang.Enum");
    if (wrapper || is_enum) {
      emit_obj_head(b, addr, ci, is_enum ? "enum" : "wrapper");
      FieldInfo f;
      sb_add(b, ",\"value\":");
      if (is_enum) {
        uint64_t name_ref = 0;
        if (get_ref_field(addr, ci, "name", &name_ref) && name_ref) {
          char *s = read_string_obj(name_ref, 512, NULL);
          if (s) sb_json_str(b, s); else sb_add(b, "null");
          free(s);
        } else sb_add(b, "null");
      } else if (find_field(ci, "value", &f)) {
        if (type_is_ref(f.type)) {
          uint64_t v = 0; rd_ref(addr + f.offset, &v);
          serialize_shallow(b, v);
        } else emit_primitive(b, addr + f.offset, f.type);
      } else sb_add(b, "null");
      (void)n;
      sb_add(b, "}");
      o->path_len--;
      return;
    }
  }
  int kind = coll_kind(ci);
  if (kind != COL_NONE) {
    int is_map = kind == COL_MAP_HASH || kind == COL_TREEMAP ||
                 (kind == COL_WRAPPER && strstr(ci->name, "Map")) ||
                 ends_with(ci->name, "SingletonMap") ||
                 ends_with(ci->name, "EmptyMap");
    emit_obj_head(b, addr, ci, kind == COL_ARRAY ? "array" :
                               is_map ? "map" : "collection");
    if (kind == COL_ARRAY && ci->component_addr) {
      ClassInfo *comp = load_class(ci->component_addr);
      if (comp) { sb_add(b, ",\"component\":"); sb_json_str(b, comp->name); }
    }
    long total = coll_size(addr, ci, kind);
    long offset = o->offset, limit = o->limit > 0 ? o->limit : o->max_elements;
    if (total >= 0) sb_addf(b, ",\"length\":%ld", total);
    sb_addf(b, ",\"offset\":%ld", offset);
    /* primitive arrays serialize inline */
    if (kind == COL_ARRAY && ci->desc[0] == '[' && ci->desc[1] &&
        ci->desc[1] != 'L' && ci->desc[1] != '[') {
      sb_add(b, ",\"elements\":[");
      int32_t len = 0; array_length(addr, &len);
      long emitted = 0;
      for (long i = offset; i < len && emitted < limit; i++) {
        if (sb_over(b)) break;
        if (emitted) sb_add(b, ",");
        emitted++;
        uint64_t slot = addr + (uint64_t)G.prof.array_data_off +
                        (uint64_t)i * (uint64_t)prim_size(ci->desc + 1);
        if (o->sensitive) sb_add(b, "\"***\"");
        else emit_primitive(b, slot, ci->desc + 1);
      }
      sb_add(b, "]");
      if (offset + emitted < len) sb_add(b, ",\"truncated\":true");
      sb_add(b, "}");
      o->path_len--;
      return;
    }
    uint64_t *elems = NULL;
    long coll_total = -1;
    int ne = coll_elements(addr, ci, kind, offset, limit, &elems, &coll_total);
    sb_add(b, is_map ? ",\"entries\":[" : ",\"elements\":[");
    for (int i = 0; i < ne; i++) {
      if (i) sb_add(b, ",");
      if (sb_over(b) || deadline_exceeded()) break;
      if (is_map) {
        /* entry node: key/value fields */
        ClassInfo *ec = obj_class(elems[i]);
        sb_add(b, "{\"key\":");
        uint64_t k = 0, v = 0;
        if (ec) get_ref_field(elems[i], ec, "key", &k);
        if (ec) get_ref_field(elems[i], ec, "value", &v);
        SerOpts sub = *o; sub.depth = o->depth > 0 ? o->depth - 1 : 0;
        sub.offset = 0; sub.limit = 0;
        if (k) serialize_value(b, k, &sub); else sb_add(b, "null");
        sb_add(b, ",\"value\":");
        SerOpts sub2 = *o; sub2.depth = o->depth > 0 ? o->depth - 1 : 0;
        sub2.offset = 0; sub2.limit = 0;
        if (v) serialize_value(b, v, &sub2); else sb_add(b, "null");
        sb_add(b, ",\"entry_ref\":"); emit_ref(b, elems[i]);
        sb_add(b, "}");
      } else if (!elems[i]) {
        sb_add(b, "null");
      } else if (o->depth <= 0) {
        serialize_shallow(b, elems[i]);
      } else {
        SerOpts sub = *o;
        sub.depth = o->depth - 1; sub.offset = 0; sub.limit = 0;
        serialize_value(b, elems[i], &sub);
      }
    }
    free(elems);
    sb_add(b, "]");
    if (total >= 0 && offset + ne < total) sb_add(b, ",\"truncated\":true");
    sb_add(b, "}");
    o->path_len--;
    return;
  }
  /* generic object */
  emit_obj_head(b, addr, ci, "object");
  if (ci->super_addr) {
    ClassInfo *sc = load_class(ci->super_addr);
    if (sc) { sb_add(b, ",\"super\":"); sb_json_str(b, sc->name); }
  }
  serialize_fields(b, addr, ci, o, 1, 0);
  sb_add(b, "}");
  o->path_len--;
}
static SerOpts ser_opts_from_req(JVal *req, int default_depth) {
  SerOpts o;
  memset(&o, 0, sizeof(o));
  o.depth = clampi((int)jll(req, "depth", default_depth), 0, 8);
  o.max_fields = clampi((int)jll(req, "max_fields", 128), 1, 2000);
  o.max_elements = clampi((int)jll(req, "max_elements", 100), 1, 5000);
  o.offset = clampl(jll(req, "offset", 0), 0, 100000000L);
  o.limit = clampl(jll(req, "limit", 0), 0, 5000);
  o.include_static = jbool(req, "include_static", 0);
  JVal *fn = jget(req, "field_names");
  if (fn && fn->type == J_ARR && fn->n > 0) {
    int cap = fn->n > 128 ? 128 : fn->n;
    const char **names =
        (const char **)calloc((size_t)cap, sizeof(const char *));
    if (names) {
      int n = 0;
      for (int i = 0; i < cap; i++) {
        JVal *s = fn->items[i];
        if (s && s->type == J_STR && s->str && s->str[0] &&
            strlen(s->str) <= 128)
          names[n++] = s->str;
      }
      if (n > 0) {
        o.field_names = names; /* one-shot process; freed with req */
        o.n_field_names = n;
      } else {
        free(names);
      }
    }
  }
  return o;
}

/* ------------------------------------------------------------------ */
/* Heap scanning (find_instances / strsearch / whorefs / calibrate)    */
/* ------------------------------------------------------------------ */

/* Read a scan chunk, skipping non-present pages via pagemap (one batched
 * pagemap read) so swapped pages are neither faulted in nor fatal. */
static ssize_t read_chunk(uint64_t pos, unsigned char *buf, size_t want) {
  if (G.fake || G.pagemap_fd < 0) return read_mem(pos, buf, want);
  uint64_t first_page = pos & ~4095ULL;
  size_t npages = (size_t)((pos + want - first_page + 4095) / 4096);
  if (npages > 1024) return read_mem(pos, buf, want);
  uint64_t entries[1024];
  ssize_t got = pread(G.pagemap_fd, entries, npages * 8,
                      (off_t)((first_page / 4096) * 8));
  if (got != (ssize_t)(npages * 8)) return read_mem(pos, buf, want);
  int any_absent = 0;
  for (size_t i = 0; i < npages; i++)
    if (!((entries[i] >> 63) & 1)) any_absent = 1;
  if (!any_absent) return read_mem(pos, buf, want);
  memset(buf, 0, want);
  for (size_t i = 0; i < npages; i++) {
    if (!((entries[i] >> 63) & 1)) continue;
    uint64_t pa = first_page + i * 4096;
    uint64_t seg_start = pa > pos ? pa : pos;
    uint64_t seg_end = pa + 4096 < pos + want ? pa + 4096 : pos + want;
    if (seg_end <= seg_start) continue;
    read_mem(seg_start, buf + (seg_start - pos), (size_t)(seg_end - seg_start));
  }
  return (ssize_t)want;
}
typedef struct {
  long scanned_bytes;
  long candidates;
  long valid_objects;
  int timed_out;
  int stopped_early;
  uint64_t next_cursor; /* 0 = scan complete */
} ScanStats;
/* Callback returns 1 to continue, 0 to stop (limit reached). */
typedef int (*ScanCb)(uint64_t addr, uint64_t klass, ClassInfo *ci, void *user);
static int region_selected(Region *r, JVal *req, int default_large) {
  if (r->perms[0] != 'r') return 0;
  JVal *spaces = jget(req, "spaces");
  if (spaces && spaces->type == J_ARR) {
    for (int i = 0; i < spaces->n; i++) {
      if (spaces->items[i]->type != J_STR) continue;
      const char *s = spaces->items[i]->str;
      if (strcmp(s, "main") == 0 && r->kind == R_MAIN) return 1;
      if (strcmp(s, "large") == 0 && r->kind == R_LARGE) return 1;
      if (strcmp(s, "alloc") == 0 && r->kind == R_ALLOC) return 1;
      if (strcmp(s, "zygote") == 0 && r->kind == R_ZYGOTE) return 1;
      if (strcmp(s, "non_moving") == 0 && r->kind == R_NONMOVING) return 1;
      if (strcmp(s, "image") == 0 && (r->kind == R_IMAGE || r->kind == R_BOOTART)) return 1;
      if (strcmp(s, "all") == 0) return 1;
    }
    return 0;
  }
  if (jbool(req, "include_all_spaces", 0))
    return r->kind == R_MAIN || r->kind == R_LARGE || r->kind == R_ALLOC ||
           r->kind == R_ZYGOTE || r->kind == R_NONMOVING ||
           (jbool(req, "include_image", 0) &&
            (r->kind == R_IMAGE || r->kind == R_BOOTART));
  if (r->kind == R_MAIN || r->kind == R_ALLOC) return 1;
  if (r->kind == R_LARGE)
    return jbool(req, "include_large", default_large);
  if ((r->kind == R_IMAGE || r->kind == R_BOOTART))
    return jbool(req, "include_image", 0);
  return 0;
}
static uint64_t parse_cursor(JVal *req) {
  JVal *v = jget(req, "cursor");
  if (!v) return 0;
  if (v->type == J_NUM) return (uint64_t)(long long)v->num;
  if (v->type == J_STR && v->str[0]) {
    uint64_t a;
    /* accept "0x..." or a bare art:// ref as cursor */
    char err[128];
    if (parse_ref_str(v->str, &a, err, sizeof(err))) return a;
    if (parse_u64_str(v->str, &a)) return a;
  }
  return 0;
}
/* Plausible klass ranges: boot image + heap spaces + any readable
 * mapping that could hold a Class object.  Precomputed per scan. */
typedef struct { uint64_t lo, hi; } Range;
static int addr_in_ranges(Range *ranges, int n, uint64_t a) {
  for (int i = 0; i < n; i++)
    if (a >= ranges[i].lo && a < ranges[i].hi) return 1;
  return 0;
}
static void scan_objects(JVal *req, int default_large, ScanCb cb, void *user,
                         ScanStats *st) {
  memset(st, 0, sizeof(*st));
  uint64_t cursor = parse_cursor(req);
  Range ranges[512]; int nr = 0;
  for (int i = 0; i < G.nreg && nr < 512; i++) {
    Region *r = &G.regs[i];
    if (r->perms[0] != 'r') continue;
    if (r->kind == R_MAIN || r->kind == R_LARGE || r->kind == R_ALLOC ||
        r->kind == R_ZYGOTE || r->kind == R_NONMOVING ||
        r->kind == R_IMAGE || r->kind == R_BOOTART || r->kind == R_ANON_RW || G.fake) {
      ranges[nr].lo = r->start; ranges[nr].hi = r->end; nr++;
    }
  }
  if (G.prof.boot_image_base && nr < 512) {
    ranges[nr].lo = G.prof.boot_image_base;
    ranges[nr].hi = G.prof.boot_image_base + (256u << 20);
    nr++;
  }
  const size_t CHUNK = 256 * 1024;
  unsigned char *buf = (unsigned char *)malloc(CHUNK);
  if (!buf) return;
  for (int ri = 0; ri < G.nreg; ri++) {
    Region *r = &G.regs[ri];
    if (!region_selected(r, req, default_large)) continue;
    uint64_t start = r->start;
    if (cursor) {
      if (r->end <= cursor) continue;
      if (start < cursor) start = cursor;
    }
    start = (start + 7) & ~7ULL;
    for (uint64_t pos = start; pos + 8 <= r->end;) {
      if (deadline_exceeded()) {
        st->timed_out = 1;
        st->next_cursor = pos;
        free(buf);
        return;
      }
      size_t want = CHUNK;
      if (pos + want > r->end) want = (size_t)(r->end - pos);
      ssize_t rr = read_chunk(pos, buf, want);
      if (rr <= 0) { pos += want; continue; }
      size_t got = (size_t)rr;
      {
        int allzero = 1;
        for (size_t zi = 0; zi + 8 <= got; zi += 8) {
          uint64_t w; memcpy(&w, buf + zi, 8);
          if (w) { allzero = 0; break; }
        }
        if (allzero) { pos += got > 8 ? got - 8 : got; if (pos + 8 > r->end) break; continue; }
        st->scanned_bytes += (long)got;
        long max_scan = jll(req, "max_scan_mb", 0) * 1024L * 1024L;
        if (max_scan > 0 && st->scanned_bytes > max_scan && !cursor) {
          st->stopped_early = 1; st->next_cursor = pos;
          free(buf); return;
        }
      }
      size_t step = got > 8 ? got - 8 : got;
      if (pos + got >= r->end) step = got;
      for (size_t off = 0; off + 8 <= got && off < step; off += 8) {
        uint64_t addr = pos + off;
        uint32_t klass32 = buf_u32(buf, (int)off + G.prof.klass_off);
        if (!klass32 || (klass32 & 7)) continue;
        uint64_t klass = untag(klass32);
        if (nr && !addr_in_ranges(ranges, nr, klass)) continue;
        st->candidates++;
        /* negative klass cache: most candidate words are not object
         * headers; do not re-parse the same bogus klass millions of
         * times. Cleared periodically so a torn GC read can recover. */
        static uint64_t neg[65536];
        static long neg_since_clear;
        unsigned nh = (unsigned)((klass >> 3) & 65535);
        if (neg[nh] == klass) continue;
        ClassInfo *ci = load_class(klass);
        if (!ci) {
          neg[nh] = klass;
          if (++neg_since_clear > 200000) { memset(neg, 0, sizeof(neg)); neg_since_clear = 0; }
          continue;
        }
        if (ci->object_size && addr + ci->object_size > r->end + 4096) continue;
        if (is_array_class(ci)) {
          int32_t alen = buf_u32(buf, (int)off + G.prof.array_length_off);
          if (alen < 0 || alen > (1 << 28)) continue;
        }
        st->valid_objects++;
        if (!cb(addr, klass, ci, user)) {
          st->stopped_early = 1;
          st->next_cursor = addr + 8;
          free(buf);
          return;
        }
        if ((st->valid_objects & 0x3fff) == 0 && deadline_exceeded()) {
          st->timed_out = 1;
          st->next_cursor = addr + 8;
          free(buf);
          return;
        }
      }
      if (got < want) break;
      pos += step;
    }
  }
  free(buf);
}
static void emit_scan_stats(StrBuf *b, ScanStats *st) {
  sb_addf(b, ",\"scanned_bytes\":%ld,\"candidates\":%ld,\"valid_objects\":%ld,"
             "\"timed_out\":%s,\"complete\":%s,\"next_cursor\":",
          st->scanned_bytes, st->candidates, st->valid_objects,
          st->timed_out ? "true" : "false",
          st->next_cursor ? "false" : "true");
  if (st->next_cursor) sb_addr(b, st->next_cursor); else sb_add(b, "null");
}
/* ---- shared response framing -------------------------------------- */
static void begin_ok(StrBuf *b, const char *mode) {
  sb_add(b, "{\"ok\":true,\"mode\":");
  sb_json_str(b, mode);
  /* v1.4 snapshot identity: non-atomic read bound to process
   * incarnation + capture window, so batch/node-link callers can
   * verify sub-results came from the same process state. */
  sb_addf(b, ",\"pid\":%d,\"starttime\":%lld"
             ",\"snapshot_id\":\"snap://%d/%lld/%lld\""
             ",\"captured_at_ms\":%lld,\"atomic\":false",
          G.pid, G.starttime, G.pid, G.starttime, G.req_start_ms,
          (long long)now_ms());
}
static void end_ok(StrBuf *b) {
  sb_addf(b, ",\"elapsed_ms\":%lld,\"read_calls\":%ld,\"read_fails\":%ld}",
          (long long)(now_ms() - G.req_start_ms), G.read_calls, G.read_fails);
}
static void emit_error(StrBuf *b, const char *mode, const char *code,
                       const char *msg) {
  sb_add(b, "{\"ok\":false,\"mode\":");
  sb_json_str(b, mode ? mode : "");
  sb_addf(b, ",\"pid\":%d,\"starttime\":%lld,\"error\":{\"code\":",
          G.pid, G.starttime);
  sb_json_str(b, code);
  sb_add(b, ",\"message\":");
  sb_json_str(b, msg);
  sb_addf(b, "},\"elapsed_ms\":%lld}",
          (long long)(now_ms() - G.req_start_ms));
}
/* ---- find_instances ------------------------------------------------ */
typedef struct {
  const char *query;
  int include_subclasses;
  long limit;
  uint64_t *addrs;
  int n, cap;
} FindCtx;
static int find_cb(uint64_t addr, uint64_t klass, ClassInfo *ci, void *user) {
  (void)klass;
  FindCtx *fc = (FindCtx *)user;
  int match = name_matches(ci->name, ci->desc, fc->query);
  if (!match && fc->include_subclasses) {
    char qd[512];
    const char *q = fc->query;
    if (q[0] == 'L' || q[0] == '[') { desc_to_dotted(q, qd, sizeof(qd)); q = qd; }
    match = class_is_subclass_of(ci, q);
  }
  if (!match) return 1;
  if (fc->n >= fc->cap) {
    int nc = fc->cap ? fc->cap * 2 : 64;
    uint64_t *na = (uint64_t *)realloc(fc->addrs, sizeof(uint64_t) * (size_t)nc);
    if (!na) return 0;
    fc->addrs = na; fc->cap = nc;
  }
  fc->addrs[fc->n++] = addr;
  return fc->n < fc->limit;
}
static void mode_find_instances(JVal *req, StrBuf *out) {
  const char *query = NULL;
  JVal *qv = JANY(req, "class_name", "class_query", "className", "class", "name", "query");
  if (qv && qv->type == J_STR) query = qv->str;
  if (!query || !*query) {
    emit_error(out, "find_instances", "bad_request", "class_name is required");
    return;
  }
  FindCtx fc;
  memset(&fc, 0, sizeof(fc));
  fc.query = query;
  fc.include_subclasses = jbool(req, "include_subclasses", 0);
  fc.limit = clampl(jll(req, "limit", 100), 1, 10000);
  ScanStats st;
  scan_objects(req, 0, find_cb, &fc, &st);
  begin_ok(out, "find_instances");
  sb_add(out, ",\"class_name\":"); sb_json_str(out, query);
  sb_addf(out, ",\"count\":%d,\"instances\":[", fc.n);
  for (int i = 0; i < fc.n; i++) {
    if (i) sb_add(out, ",");
    if (sb_over(out)) break;
    ClassInfo *ci = obj_class(fc.addrs[i]);
    emit_obj_head(out, fc.addrs[i], ci, "instance");
    if (ci) sb_addf(out, ",\"object_size\":%u", ci->object_size);
    sb_add(out, "}");
  }
  sb_add(out, "]");
  emit_scan_stats(out, &st);
  end_ok(out);
  free(fc.addrs);
}
/* ---- strsearch ----------------------------------------------------- */
typedef struct {
  const char *query;
  int case_insensitive;
  long limit;
  struct { uint64_t addr; char *value; int length; } *hits;
  int n, cap;
} StrCtx;
static int str_cb(uint64_t addr, uint64_t klass, ClassInfo *ci, void *user) {
  (void)klass;
  StrCtx *sc = (StrCtx *)user;
  if (!is_string_class(ci)) return 1;
  int len = -1;
  char *s = read_string_obj(addr, 65536, &len);
  if (!s) return 1;
  int match = sc->case_insensitive ? contains_ci(s, sc->query)
                                   : strstr(s, sc->query) != NULL;
  if (!match) { free(s); return 1; }
  if (sc->n >= sc->cap) {
    int nc = sc->cap ? sc->cap * 2 : 64;
    void *nh = realloc(sc->hits, sizeof(*sc->hits) * (size_t)nc);
    if (!nh) { free(s); return 0; }
    sc->hits = nh; sc->cap = nc;
  }
  sc->hits[sc->n].addr = addr;
  sc->hits[sc->n].value = s;
  sc->hits[sc->n].length = len;
  sc->n++;
  return sc->n < sc->limit;
}
static void mode_strsearch(JVal *req, StrBuf *out) {
  const char *query = NULL;
  JVal *qv = JANY(req, "query", "substring", "contains", "text", "q");
  if (qv && qv->type == J_STR) query = qv->str;
  if (!query || !*query) {
    emit_error(out, "strsearch", "bad_request", "query substring is required");
    return;
  }
  StrCtx sc;
  memset(&sc, 0, sizeof(sc));
  sc.query = query;
  sc.case_insensitive = jbool(req, "case_insensitive", 0);
  sc.limit = clampl(jll(req, "limit", 100), 1, 10000);
  ScanStats st;
  scan_objects(req, 1, str_cb, &sc, &st);
  begin_ok(out, "strsearch");
  sb_add(out, ",\"query\":"); sb_json_str(out, query);
  sb_addf(out, ",\"count\":%d,\"hits\":[", sc.n);
  for (int i = 0; i < sc.n; i++) {
    if (i) sb_add(out, ",");
    if (sb_over(out)) break;
    ClassInfo *ci = obj_class(sc.hits[i].addr);
    emit_obj_head(out, sc.hits[i].addr, ci, "string");
    sb_addf(out, ",\"length\":%d,\"value\":", sc.hits[i].length);
    if (value_looks_sensitive(sc.hits[i].value)) sb_add(out, "\"***\"");
    else sb_json_str(out, sc.hits[i].value);
    sb_add(out, "}");
    free(sc.hits[i].value);
  }
  sb_add(out, "]");
  emit_scan_stats(out, &st);
  end_ok(out);
  free(sc.hits);
}
/* ---- whorefs ------------------------------------------------------- */
typedef struct {
  uint64_t target;
  long limit;
  struct {
    uint64_t holder;
    char holder_class[256];
    char field[160];
    int is_array_elem;
    long elem_index;
  } *hits;
  int n, cap;
} WhoCtx;
static int who_add(WhoCtx *wc, uint64_t holder, ClassInfo *hc,
                   const char *field, int is_elem, long elem_idx) {
  if (wc->n >= wc->cap) {
    int nc = wc->cap ? wc->cap * 2 : 64;
    void *nh = realloc(wc->hits, sizeof(*wc->hits) * (size_t)nc);
    if (!nh) return 0;
    wc->hits = nh; wc->cap = nc;
  }
  wc->hits[wc->n].holder = holder;
  snprintf(wc->hits[wc->n].holder_class, sizeof(wc->hits[wc->n].holder_class),
           "%s", hc ? hc->name : "");
  snprintf(wc->hits[wc->n].field, sizeof(wc->hits[wc->n].field), "%s", field);
  wc->hits[wc->n].is_array_elem = is_elem;
  wc->hits[wc->n].elem_index = elem_idx;
  wc->n++;
  return wc->n < wc->limit;
}
static int who_cb(uint64_t addr, uint64_t klass, ClassInfo *ci, void *user) {
  (void)klass;
  WhoCtx *wc = (WhoCtx *)user;
  if (addr == wc->target) return 1;
  if (is_array_class(ci)) {
    if (ci->desc[1] == 'L' || ci->desc[1] == '[') {
      int32_t len = 0;
      if (array_length(addr, &len) && len > 0 && len < (1 << 24)) {
        long check = len > 100000 ? 100000 : len;
        for (long i = 0; i < check; i++) {
          uint64_t e = 0;
          array_ref_at(addr, (int)i, &e);
          if (e == wc->target)
            if (!who_add(wc, addr, ci, "[]", 1, i)) return 0;
        }
      }
    }
    return 1;
  }
  ClassInfo *chain[64];
  int nchain = hierarchy(ci, chain, 64);
  for (int i = 0; i < nchain; i++) {
    load_fields(chain[i]);
    for (int j = 0; j < chain[i]->nfields; j++) {
      FieldInfo *f = &chain[i]->fields[j];
      if (f->is_static || !type_is_ref(f->type)) continue;
        if (strncmp(f->name, "shadow$_", 8) == 0) continue;
      uint64_t v = 0;
      if (rd_ref(addr + f->offset, &v) && v == wc->target) {
        char fname[160];
        snprintf(fname, sizeof(fname), "%s.%s", chain[i]->name, f->name);
        if (!who_add(wc, addr, ci, fname, 0, -1)) return 0;
      }
    }
  }
  return 1;
}
static void mode_whorefs(JVal *req, StrBuf *out, int summary_only) {
  uint64_t target;
  char err[256];
  if (!request_ref(req, &target, err, sizeof(err))) {
    emit_error(out, "whorefs", "bad_ref", err);
    return;
  }
  WhoCtx wc;
  memset(&wc, 0, sizeof(wc));
  wc.target = target;
  wc.limit = clampl(jll(req, "limit", summary_only ? 20 : 100), 1, 10000);
  ScanStats st;
  scan_objects(req, 1, who_cb, &wc, &st);
  /* static holders among classes we already know about */
  if (jbool(req, "include_static", 1)) {
    for (int h = 0; h < CLASS_HASH_SIZE && wc.n < wc.limit; h++) {
      for (ClassInfo *ci = g_class_hash[h]; ci && wc.n < wc.limit; ci = ci->next) {
        if (!ci->valid) continue;
        load_fields(ci);
        for (int j = 0; j < ci->nfields; j++) {
          FieldInfo *f = &ci->fields[j];
          if (!f->is_static || !type_is_ref(f->type)) continue;
          uint64_t v = 0;
          if (rd_ref(ci->addr + f->offset, &v) && v == target) {
            char fname[160];
            snprintf(fname, sizeof(fname), "%s.%s (static)", ci->name, f->name);
            who_add(&wc, ci->addr, ci, fname, 0, -1);
          }
        }
      }
      if (deadline_exceeded()) break;
    }
  }
  begin_ok(out, "whorefs");
  sb_add(out, ",\"target_ref\":"); emit_ref(out, target);
  sb_add(out, ",\"target_addr\":"); sb_addr(out, target);
  ClassInfo *tc = obj_class(target);
  sb_add(out, ",\"target_class\":");
  if (tc) sb_json_str(out, tc->name); else sb_add(out, "null");
  sb_addf(out, ",\"count\":%d,\"holders\":[", wc.n);
  for (int i = 0; i < wc.n; i++) {
    if (i) sb_add(out, ",");
    if (sb_over(out)) break;
    sb_add(out, "{\"holder_ref\":"); emit_ref(out, wc.hits[i].holder);
    sb_add(out, ",\"holder_addr\":"); sb_addr(out, wc.hits[i].holder);
    sb_add(out, ",\"holder_class\":"); sb_json_str(out, wc.hits[i].holder_class);
    sb_add(out, ",\"field\":"); sb_json_str(out, wc.hits[i].field);
    if (wc.hits[i].is_array_elem)
      sb_addf(out, ",\"element_index\":%ld", wc.hits[i].elem_index);
    sb_add(out, "}");
  }
  sb_add(out, "]");
  emit_scan_stats(out, &st);
  end_ok(out);
  free(wc.hits);
}
/* ---- inspect_object ------------------------------------------------ */
static void mode_inspect_object(JVal *req, StrBuf *out) {
  uint64_t addr;
  char err[256];
  if (!request_ref(req, &addr, err, sizeof(err))) {
    emit_error(out, "inspect_object", "bad_ref", err);
    return;
  }
  if (!addr || !addr_readable(addr)) {
    char msg[256];
    snprintf(msg, sizeof(msg), "address 0x%" PRIx64 " is not readable in pid %d",
             addr, G.pid);
    emit_error(out, "inspect_object", "unreadable", msg);
    return;
  }
  SerOpts o = ser_opts_from_req(req, 2);
  begin_ok(out, "inspect_object");
  sb_add(out, ",\"object\":");
  ClassInfo *meta = obj_class(addr);
  ClassInfo *as_class = (meta && class_is(meta, "java.lang.Class"))
                            ? load_class(addr) : NULL;
  if (as_class && !class_is(as_class, "java.lang.Class")) {
    /* inspecting a Class object: show its static fields */
    emit_obj_head(out, addr, meta, "class");
    sb_add(out, ",\"target_class\":");
    sb_json_str(out, as_class->name);
    sb_add(out, ",\"descriptor\":");
    sb_json_str(out, as_class->desc);
    SerOpts so = o;
    so.include_static = 1;
    serialize_fields(out, addr, as_class, &so, 1, 1);
    sb_add(out, "}");
  } else {
    serialize_value(out, addr, &o);
  }
  ClassInfo *ci = obj_class(addr);
  if (ci) {
    sb_add(out, ",\"class_info\":{\"name\":");
    sb_json_str(out, ci->name);
    sb_add(out, ",\"descriptor\":"); sb_json_str(out, ci->desc);
    sb_add(out, ",\"class_ref\":"); emit_ref(out, ci->addr);
    sb_addf(out, ",\"object_size\":%u,\"class_size\":%u,\"access\":%u,"
                 "\"status\":%u,\"num_ref_instance_fields\":%u,"
                 "\"num_ref_static_fields\":%u",
            ci->object_size, ci->class_size, ci->access, ci->status,
            ci->num_ref_i, ci->num_ref_s);
    if (ci->dex_location[0]) {
      sb_add(out, ",\"dex_location\":");
      sb_json_str(out, ci->dex_location);
    }
    if (ci->dex) {
      DexClassDef def;
      if (dex_class_def(ci->dex, ci->dex_type_idx, &def)) {
        sb_addf(out, ",\"dex_class_def\":{\"access\":%u,\"super_type_idx\":%u,"
                     "\"class_data_off\":%u}",
                def.access, def.super_idx, def.class_data_off);
        if (def.source_idx != 0xffffffffu) {
          char src[256];
          if (dex_string(ci->dex, def.source_idx, src, sizeof(src))) {
            sb_add(out, ",\"source_file\":");
            sb_json_str(out, src);
          }
        }
      }
    }
    sb_add(out, "}");
  }
  if (jbool(req, "include_who_refs", 0)) {
    /* summary scan with whatever deadline remains */
    StrBuf sub;
    sb_init(&sub, G.max_output / 4);
    JVal *saved_limit = jget(req, "limit");
    (void)saved_limit;
    mode_whorefs(req, &sub, 1);
    sb_add(out, ",\"who_refs\":");
    sb_add(out, sub.s ? sub.s : "null");
    sb_free(&sub);
  }
  end_ok(out);
}

/* ---- compose_walk (v2.0 native single-call Compose walk) ------------ */
/*
 * One native call walks SemanticsOwner/LayoutNode for every
 * AndroidComposeView the daemon found via view_tree, replacing the
 * daemon's multi-round batch BFS (per-level LayoutNode chunks +
 * depth-5 semantics-config chunks + measure-delegate chunks, each a
 * process spawn with sanitizer-cap split retries). The daemon keeps
 * view_tree (roots discovery/display filtering/ACV bounds) and the
 * a11y merge/calibration; everything between is this walk.
 *
 * Request:  {mode:"compose_walk", pid, profile,
 *            acv_refs:["art://...", ...],          // 1..16 ACVs
 *            acv_bounds:[[l,t,r,b]|null, ...],     // parallel, optional
 *            max_nodes:500, max_depth:48,          // caps (clamped)
 *            budget_ms:<soft budget>, timeout_ms:<hard deadline>}
 *           (target_ref alone is accepted as a one-ACV shorthand.)
 * Response: {ok, mode, pid, starttime, snapshot_id, ...,
 *            compose_found, semantics_available, obfuscated,
 *            roots:[{index,acv_ref,root_ref,semantics_owner_ref,
 *                    obfuscated,unreadable,error?,bounds?}],
 *            nodes:[compact node, ...],   // BFS order, all LayoutNodes
 *            layout_node_count, semantics_node_count,
 *            cfg_total, cfg_fetched, layout_levels,
 *            max_nodes, max_depth, budget_ms, walk_ms,
 *            truncated, degraded, degrade_reasons:[...]}
 * Node (empty fields omitted): ref, parent_ref, child_refs,
 * root_index, depth, path, semantics_id, has_semantics,
 * bounds_raw "[l,t,r,b]" (accumulated, incl. ACV abs offset;
 * a11y calibration is still the daemon's job), size [w,h] only
 * when bounds_raw is absent, bounds_source
 * (layout_node|measure_delegate), bounds_confidence
 * (medium|low; low = identical sibling bounds, missing placement),
 * and flattened semantics: merge_descendants, clear_semantics,
 * props_keys, test_tag, texts, content_descriptions, editable_text,
 * state_description, pane_title, error, role, role_value, actions
 * (names), action_details [{name,label?,class?}] only for actions
 * carrying a label/class, custom_actions (labels), selected,
 * focused, disabled, heading, password, editable,
 * selectable_group, is_container, is_dialog, is_popup,
 * hide_from_accessibility, invisible_to_user, toggleable_state,
 * collection, collection_item, progress, scroll_ranges,
 * traversal_index, live_region, ime_action, max_text_length,
 * text_selection_range.
 *
 * Semantics mirror the daemon's v1.9 parsers (field-whitelist era):
 * children via _zSortedChildren/_foldedChildren/_unfoldedChildren
 * MutableVector content+size (wrapper-unwrapped one level),
 * geometry via lastSize/lastOffsetFromParent packed longs with
 * layoutDelegate.measurePassDelegate fallback for older Compose,
 * semantics via _semanticsConfiguration props MutableScatterMap
 * key/value arrays. Password-node text is masked here, before it
 * leaves the process, regardless of caller redaction settings.
 * Obfuscated builds (root/semanticsOwner renamed, e.g. ChatGPT)
 * degrade explicitly: roots[].obfuscated=true,
 * semantics_available=false, no fabricated tree. Budget expiry,
 * node/depth/child/props/output caps all return the partial tree
 * with degraded=true and named degrade_reasons instead of failing
 * or silently truncating.
 */
#define CW_MAX_ROOTS 16
#define CW_MAX_PROPS 64
#define CW_MAX_TEXTS 16
#define CW_MAX_ACTIONS 32
#define CW_MAX_CHILDREN 1024
#define CW_STR_CAP 1024

typedef struct { char *name, *label, *cls; } CwAction;
typedef struct {
  int refcount;
  int merge, clear;
  char *props[CW_MAX_PROPS];
  int nprops;
  char *test_tag;
  char *texts[CW_MAX_TEXTS];
  int ntexts;
  char *descs[CW_MAX_TEXTS];
  int ndescs;
  char *editable_text, *state_desc, *pane_title, *error;
  char *role;
  int role_value, has_role;
  CwAction actions[CW_MAX_ACTIONS];
  int nactions;
  CwAction custom[CW_MAX_ACTIONS];
  int ncustom;
  int selected, has_selected, focused, has_focused;
  int disabled, heading, password, editable, selectable_group;
  int is_container, is_dialog, is_popup, hide_a11y, invisible;
  char *toggleable;
  int coll_rows, coll_cols, coll_flags;       /* bit0 rows, bit1 cols */
  int item_row, item_col, item_rspan, item_cspan, item_selected;
  int item_flags; /* bit0..3 row/col/rspan/cspan, bit4 selected set */
  double prog_cur, prog_min, prog_max;
  int prog_steps, prog_flags; /* bit0 cur, bit1 min, bit2 max, bit3 steps */
  char *scroll_ranges[4];
  int nscroll;
  double traversal;
  int has_traversal;
  char *live_region, *ime_action;
  int max_text_len, has_max_text_len;
  char *text_sel_range;
} CwSem;

typedef struct {
  uint64_t addr, parent;
  int root_index, depth;
  char *path;
  int sem_id, has_sem_id;
  uint64_t *children;
  int nchildren;
  int size_w, size_h, has_size;
  int bounds[4], has_bounds;
  const char *bounds_source; /* "", layout_node, measure_delegate */
  int bounds_low;
  CwSem *sem;
} CwNode;

typedef struct {
  uint64_t acv, root, owner;
  int obfuscated, unreadable;
  const char *error; /* "", unreadable, acv_class_mismatch */
  int bounds[4], has_bounds;
} CwRoot;

typedef struct {
  CwNode *nodes;
  int nnodes, capnodes;
  uint64_t *visited;
  int visited_cap; /* power of two */
  uint64_t *cfg_seen;
  CwSem **cfg_sems;
  int ncfg_seen, capcfg_seen;
  int cfg_total, cfg_fetched, sem_count, layout_levels;
  int max_nodes, max_depth;
  int64_t budget_deadline_ms;
  const char *reasons[16];
  int nreasons;
} CwCtx;

static void cw_degrade(CwCtx *ctx, const char *reason) {
  for (int i = 0; i < ctx->nreasons; i++)
    if (strcmp(ctx->reasons[i], reason) == 0) return;
  if (ctx->nreasons < 16) ctx->reasons[ctx->nreasons++] = reason;
}
static int cw_expired(CwCtx *ctx) {
  return now_ms() >= ctx->budget_deadline_ms || deadline_exceeded();
}
static int cw_visited_add(CwCtx *ctx, uint64_t addr) {
  unsigned h = (unsigned)((addr >> 3) * 2654435761u) &
               (unsigned)(ctx->visited_cap - 1);
  while (ctx->visited[h]) {
    if (ctx->visited[h] == addr) return 0;
    h = (h + 1) & (unsigned)(ctx->visited_cap - 1);
  }
  ctx->visited[h] = addr;
  return 1;
}

/* ---- typed field readers (by name, through the hierarchy) ---- */
static int cw_ref_field(uint64_t obj, ClassInfo *ci, const char *name,
                        uint64_t *out) {
  *out = 0;
  return get_ref_field(obj, ci, name, out) && *out != 0;
}
static int cw_bool_field(uint64_t obj, ClassInfo *ci, const char *name,
                         int *out) {
  FieldInfo f;
  if (!find_field(ci, name, &f) || f.type[0] != 'Z') return 0;
  uint32_t v = 0;
  if (!rd_u32(obj + f.offset, &v)) return 0;
  *out = (v & 0xff) != 0;
  return 1;
}
static int cw_long_field(uint64_t obj, ClassInfo *ci, const char *name,
                         int64_t *out) {
  FieldInfo f;
  if (!find_field(ci, name, &f) || f.type[0] != 'J') return 0;
  uint64_t v = 0;
  if (!rd_u64(obj + f.offset, &v)) return 0;
  *out = (int64_t)v;
  return 1;
}
static int cw_float_field(uint64_t obj, ClassInfo *ci, const char *name,
                          double *out) {
  FieldInfo f;
  if (!find_field(ci, name, &f)) return 0;
  if (f.type[0] == 'F') {
    float v = 0;
    if (!read_full(obj + f.offset, &v, 4)) return 0;
    *out = v;
    return 1;
  }
  if (f.type[0] == 'D') return read_full(obj + f.offset, out, 8);
  if (f.type[0] == 'I') {
    int32_t v = 0;
    if (!rd_i32(obj + f.offset, &v)) return 0;
    *out = v;
    return 1;
  }
  return 0;
}
/* Compose packed IntSize/IntOffset: hi<<32|lo, signed halves.
 * IntOffset.Unspecified and other sentinels fall outside the
 * plausible coordinate range and are rejected. */
static int cw_unpack_packed(int64_t v, int *hi, int *lo) {
  int h = (int)(int32_t)(v >> 32);
  int l = (int)(int32_t)(v & 0xffffffffLL);
  if (h < -100000 || h > 100000 || l < -100000 || l > 100000) return 0;
  *hi = h;
  *lo = l;
  return 1;
}

/* ---- semantics value readers ---- */
/* String/CharSequence/AnnotatedString/enum/value-class-wrapped
 * string -> malloc'd UTF-8 (caller frees) or NULL. */
static char *cw_string_value(uint64_t addr, int depth) {
  if (!addr || depth > 3) return NULL;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return NULL;
  if (is_string_class(ci)) return read_string_obj(addr, CW_STR_CAP, NULL);
  if (ends_with(ci->name, "text.AnnotatedString")) {
    uint64_t inner = 0;
    if (cw_ref_field(addr, ci, "text", &inner))
      return cw_string_value(inner, depth + 1);
    return NULL;
  }
  if (is_charseq(ci)) return charseq_text(addr, ci, CW_STR_CAP, NULL);
  if (class_is_subclass_of(ci, "java.lang.Enum")) {
    uint64_t inner = 0;
    if (cw_ref_field(addr, ci, "name", &inner))
      return cw_string_value(inner, depth + 1);
    return NULL;
  }
  /* value class wrapping a String, or a holder with a text field */
  const char *names[] = {"value", "text", NULL};
  for (int i = 0; names[i]; i++) {
    FieldInfo f;
    if (!find_field(ci, names[i], &f) || !type_is_ref(f.type)) continue;
    uint64_t inner = 0;
    if (rd_ref(addr + f.offset, &inner) && inner && inner != addr) {
      char *s = cw_string_value(inner, depth + 1);
      if (s) return s;
    }
  }
  return NULL;
}
/* Boxed/value-class int (Integer, Role, ToggleableState, ...). */
static int cw_int_value(uint64_t addr, int depth, int *out) {
  if (!addr || depth > 3) return 0;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return 0;
  const char *names[] = {"value", "ordinal", NULL};
  for (int i = 0; names[i]; i++) {
    FieldInfo f;
    if (!find_field(ci, names[i], &f)) continue;
    if (type_is_ref(f.type)) {
      uint64_t inner = 0;
      if (rd_ref(addr + f.offset, &inner) && inner && inner != addr &&
          cw_int_value(inner, depth + 1, out))
        return 1;
      continue;
    }
    int32_t v = 0;
    switch (f.type[0]) {
      case 'I': case 'S': case 'B': case 'C':
        if (!rd_i32(addr + f.offset, &v)) return 0;
        *out = f.type[0] == 'S' ? (int)(int16_t)v
               : f.type[0] == 'B' ? (int)(int8_t)v : v;
        return 1;
      case 'J': {
        uint64_t lv = 0;
        if (!rd_u64(addr + f.offset, &lv)) return 0;
        if ((int64_t)lv < INT_MIN || (int64_t)lv > INT_MAX) return 0;
        *out = (int)lv;
        return 1;
      }
      default: break;
    }
  }
  return 0;
}
static int cw_bool_value(uint64_t addr, int *out) {
  if (!addr) return 0;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return 0;
  return cw_bool_field(addr, ci, "value", out);
}
static int cw_float_value(uint64_t addr, double *out) {
  if (!addr) return 0;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return 0;
  return cw_float_field(addr, ci, "value", out);
}
/* List elements: java.util collections via coll_*, plus the
 * holder shapes Compose uses (SingletonList element, persistent /
 * wrapper lists exposing element/elements/list/content). Returns
 * count; *out is malloc'd (caller frees), elements may be 0. */
static int cw_list_elements(uint64_t addr, int cap, uint64_t **out,
                            int depth) {
  *out = NULL;
  if (!addr || cap <= 0 || depth > 3) return 0;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return 0;
  int kind = coll_kind(ci);
  if (kind != COL_NONE) {
    int n = coll_elements(addr, ci, kind, 0, cap, out, NULL);
    return n > 0 ? n : 0;
  }
  uint64_t inner = 0;
  if (cw_ref_field(addr, ci, "element", &inner)) {
    *out = (uint64_t *)malloc(sizeof(uint64_t));
    if (!*out) return 0;
    (*out)[0] = inner;
    return 1;
  }
  const char *names[] = {"elements", "list", "content", NULL};
  for (int i = 0; names[i]; i++) {
    if (cw_ref_field(addr, ci, names[i], &inner) && inner != addr) {
      int n = cw_list_elements(inner, cap, out, depth + 1);
      if (n > 0) return n;
    }
  }
  return 0;
}
static int cw_string_list(uint64_t addr, char **out, int max) {
  char *single = cw_string_value(addr, 0);
  if (single) {
    if (!*single) { free(single); return 0; }
    out[0] = single;
    return 1;
  }
  uint64_t *elems = NULL;
  int n = cw_list_elements(addr, max, &elems, 0);
  int got = 0;
  for (int i = 0; i < n && got < max; i++) {
    char *s = elems[i] ? cw_string_value(elems[i], 0) : NULL;
    if (s && *s) out[got++] = s;
    else free(s);
  }
  free(elems);
  return got;
}
static void cw_mask_sensitive(char **s) {
  if (s && *s && value_looks_sensitive(*s)) {
    free(*s);
    *s = xstrdup("***");
  }
}
static const char *const cw_action_keys[] = {
  "OnClick", "OnLongClick", "RequestFocus", "ScrollBy",
  "ScrollByOffset", "ScrollToIndex", "PageUp", "PageDown",
  "PageLeft", "PageRight", "Expand", "Collapse", "Dismiss",
  "SetText", "SetSelection", "SetProgress", "CopyText", "CutText",
  "PasteText", "InsertTextAtCursor", "OnImeAction",
  "GetTextLayoutResult", "IndexForKey", "GetScrollViewportLength",
  "SetTextSubstitution", "ShowTextSubstitution",
  "ClearTextSubstitution", "OnAutofillText", "OnFillData", NULL
};
static int cw_is_action_key(const char *name) {
  for (int i = 0; cw_action_keys[i]; i++)
    if (strcmp(name, cw_action_keys[i]) == 0) return 1;
  return 0;
}
static void cw_parse_action(const char *name, uint64_t addr, CwAction *act) {
  memset(act, 0, sizeof(*act));
  act->name = xstrdup(name);
  if (!addr) return;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return;
  uint64_t inner = 0;
  if (cw_ref_field(addr, ci, "label", &inner))
    act->label = cw_string_value(inner, 0);
  if (cw_ref_field(addr, ci, "action", &inner)) {
    ClassInfo *ac = obj_class(inner);
    if (ac && ac->name[0]) act->cls = xstrdup(ac->name);
  } else if (ci->name[0]) {
    act->cls = xstrdup(ci->name);
  }
}
static void cw_add_action(CwAction *arr, int *n, const char *name,
                          uint64_t addr) {
  if (*n >= CW_MAX_ACTIONS) return;
  cw_parse_action(name, addr, &arr[*n]);
  (*n)++;
}

static CwSem *cw_parse_semantics(uint64_t cfg, CwCtx *ctx) {
  ClassInfo *ci = obj_class(cfg);
  if (!ci) return NULL;
  CwSem *sem = (CwSem *)calloc(1, sizeof(CwSem));
  if (!sem) return NULL;
  sem->refcount = 1;
  cw_bool_field(cfg, ci, "isMergingSemanticsOfDescendants", &sem->merge);
  cw_bool_field(cfg, ci, "isClearingSemantics", &sem->clear);
  uint64_t props = 0;
  if (!cw_ref_field(cfg, ci, "props", &props)) return sem;
  ClassInfo *pci = obj_class(props);
  if (!pci) return sem;
  uint64_t keys = 0, values = 0;
  if (!cw_ref_field(props, pci, "keys", &keys) ||
      !cw_ref_field(props, pci, "values", &values))
    return sem;
  int32_t klen = 0, vlen = 0;
  if (!array_length(keys, &klen) || !array_length(values, &vlen))
    return sem;
  int total = klen < vlen ? klen : vlen;
  if (total > 4096) { /* torn/garbage scatter map: bounded scan */
    cw_degrade(ctx, "props_cap");
    total = 4096;
  }
  /* first pass: key names + value addrs; Password must be known
   * before any text is extracted so it can be masked in-process */
  char *names[CW_MAX_PROPS];
  uint64_t vals[CW_MAX_PROPS];
  int n = 0;
  for (int i = 0; i < total && n < CW_MAX_PROPS; i++) {
    uint64_t key = 0, val = 0;
    array_ref_at(keys, i, &key);
    if (!key) continue; /* scatter-map empty slot */
    ClassInfo *kci = obj_class(key);
    if (!kci) continue;
    uint64_t name_ref = 0;
    if (!cw_ref_field(key, kci, "name", &name_ref)) continue;
    char *name = cw_string_value(name_ref, 0);
    if (!name || !*name) { free(name); continue; }
    array_ref_at(values, i, &val);
    names[n] = name;
    vals[n] = val;
    n++;
    if (strcmp(name, "Password") == 0) sem->password = 1;
  }
  for (int i = 0; i < n; i++) {
    const char *name = names[i];
    uint64_t val = vals[i];
    sem->props[sem->nprops++] = names[i]; /* ownership moves */
    int iv = 0, bv = 0;
    double fv = 0;
    if (strcmp(name, "TestTag") == 0) {
      sem->test_tag = cw_string_value(val, 0);
    } else if (strcmp(name, "Text") == 0) {
      sem->ntexts = cw_string_list(val, sem->texts, CW_MAX_TEXTS);
    } else if (strcmp(name, "ContentDescription") == 0) {
      sem->ndescs = cw_string_list(val, sem->descs, CW_MAX_TEXTS);
    } else if (strcmp(name, "EditableText") == 0 ||
               strcmp(name, "InputText") == 0) {
      sem->editable_text = cw_string_value(val, 0);
      if (!sem->editable_text) {
        char *one[1] = {NULL};
        if (cw_string_list(val, one, 1) > 0) sem->editable_text = one[0];
      }
    } else if (strcmp(name, "StateDescription") == 0) {
      sem->state_desc = cw_string_value(val, 0);
    } else if (strcmp(name, "PaneTitle") == 0) {
      sem->pane_title = cw_string_value(val, 0);
    } else if (strcmp(name, "Error") == 0) {
      sem->error = cw_string_value(val, 0);
    } else if (strcmp(name, "Role") == 0) {
      if (cw_int_value(val, 0, &iv)) {
        static const char *const roles[] = {
          "Button", "Checkbox", "Switch", "RadioButton", "Tab",
          "Image", "DropdownList"
        };
        sem->has_role = 1;
        sem->role_value = iv;
        if (iv >= 0 && iv < 7) {
          sem->role = xstrdup(roles[iv]);
        } else {
          char buf[32];
          snprintf(buf, sizeof(buf), "Role(%d)", iv);
          sem->role = xstrdup(buf);
        }
      } else {
        sem->role = cw_string_value(val, 0);
        sem->has_role = sem->role != NULL;
      }
    } else if (strcmp(name, "Selected") == 0) {
      if (cw_bool_value(val, &bv)) { sem->selected = bv; sem->has_selected = 1; }
    } else if (strcmp(name, "Focused") == 0) {
      if (cw_bool_value(val, &bv)) { sem->focused = bv; sem->has_focused = 1; }
    } else if (strcmp(name, "Disabled") == 0) {
      sem->disabled = cw_bool_value(val, &bv) ? bv : 1;
    } else if (strcmp(name, "Heading") == 0) {
      sem->heading = 1;
    } else if (strcmp(name, "Password") == 0) {
      sem->password = 1;
    } else if (strcmp(name, "IsEditable") == 0) {
      sem->editable = cw_bool_value(val, &bv) ? bv : 1;
    } else if (strcmp(name, "SelectableGroup") == 0) {
      sem->selectable_group = 1;
    } else if (strcmp(name, "IsContainer") == 0) {
      sem->is_container = 1;
    } else if (strcmp(name, "IsDialog") == 0) {
      sem->is_dialog = 1;
    } else if (strcmp(name, "IsPopup") == 0) {
      sem->is_popup = 1;
    } else if (strcmp(name, "HideFromAccessibility") == 0) {
      sem->hide_a11y = 1;
    } else if (strcmp(name, "InvisibleToUser") == 0) {
      sem->invisible = 1;
    } else if (strcmp(name, "ToggleableState") == 0) {
      sem->toggleable = cw_string_value(val, 0);
      if (!sem->toggleable && cw_int_value(val, 0, &iv)) {
        static const char *const states[] = {"On", "Off", "Indeterminate"};
        sem->toggleable = xstrdup(states[clampi(iv, 0, 2)]);
      }
    } else if (strcmp(name, "CollectionInfo") == 0) {
      ClassInfo *vci = val ? obj_class(val) : NULL;
      int32_t v32 = 0;
      if (vci && get_int_field(val, vci, "rowCount", &v32)) {
        sem->coll_rows = v32; sem->coll_flags |= 1;
      }
      if (vci && get_int_field(val, vci, "columnCount", &v32)) {
        sem->coll_cols = v32; sem->coll_flags |= 2;
      }
    } else if (strcmp(name, "CollectionItemInfo") == 0) {
      ClassInfo *vci = val ? obj_class(val) : NULL;
      int32_t v32 = 0;
      if (vci && get_int_field(val, vci, "rowIndex", &v32)) {
        sem->item_row = v32; sem->item_flags |= 1;
      }
      if (vci && get_int_field(val, vci, "columnIndex", &v32)) {
        sem->item_col = v32; sem->item_flags |= 2;
      }
      if (vci && get_int_field(val, vci, "rowSpan", &v32)) {
        sem->item_rspan = v32; sem->item_flags |= 4;
      }
      if (vci && get_int_field(val, vci, "columnSpan", &v32)) {
        sem->item_cspan = v32; sem->item_flags |= 8;
      }
      if (vci && cw_bool_field(val, vci, "selected", &bv)) {
        sem->item_selected = bv; sem->item_flags |= 16;
      }
    } else if (strcmp(name, "ProgressBarRangeInfo") == 0) {
      ClassInfo *vci = val ? obj_class(val) : NULL;
      int32_t v32 = 0;
      if (vci && cw_float_field(val, vci, "current", &fv)) {
        sem->prog_cur = fv; sem->prog_flags |= 1;
      }
      uint64_t range = 0;
      if (vci && cw_ref_field(val, vci, "range", &range)) {
        ClassInfo *rci = obj_class(range);
        if (rci && cw_float_field(range, rci, "start", &fv)) {
          sem->prog_min = fv; sem->prog_flags |= 2;
        }
        if (rci && cw_float_field(range, rci, "endInclusive", &fv)) {
          sem->prog_max = fv; sem->prog_flags |= 4;
        }
      }
      if (vci && get_int_field(val, vci, "steps", &v32)) {
        sem->prog_steps = v32; sem->prog_flags |= 8;
      }
    } else if (strcmp(name, "HorizontalScrollAxisRange") == 0 ||
               strcmp(name, "VerticalScrollAxisRange") == 0) {
      /* value/maxValue are lambdas in the heap; presence only */
      if (sem->nscroll < 4) sem->scroll_ranges[sem->nscroll++] = xstrdup(name);
    } else if (strcmp(name, "TraversalIndex") == 0) {
      if (cw_float_value(val, &fv)) {
        sem->traversal = fv; sem->has_traversal = 1;
      }
    } else if (strcmp(name, "LiveRegion") == 0 ||
               strcmp(name, "ImeAction") == 0) {
      char *s = cw_string_value(val, 0);
      if (!s && cw_int_value(val, 0, &iv)) {
        char buf[48];
        snprintf(buf, sizeof(buf), "%s(%d)",
                 strcmp(name, "LiveRegion") == 0 ? "LiveRegion" : "ImeAction",
                 iv);
        s = xstrdup(buf);
      }
      if (strcmp(name, "LiveRegion") == 0) sem->live_region = s;
      else sem->ime_action = s;
    } else if (strcmp(name, "MaxTextLength") == 0) {
      if (cw_int_value(val, 0, &iv)) {
        sem->max_text_len = iv; sem->has_max_text_len = 1;
      }
    } else if (strcmp(name, "TextSelectionRange") == 0) {
      ClassInfo *vci = val ? obj_class(val) : NULL;
      int64_t packed = 0;
      int hi = 0, lo = 0;
      if (vci && cw_long_field(val, vci, "packedValue", &packed) &&
          cw_unpack_packed(packed, &hi, &lo)) {
        char buf[32];
        snprintf(buf, sizeof(buf), "%d..%d", hi, lo);
        sem->text_sel_range = xstrdup(buf);
      }
    } else if (strcmp(name, "CustomActions") == 0) {
      uint64_t *elems = NULL;
      int ne = cw_list_elements(val, CW_MAX_ACTIONS, &elems, 0);
      for (int j = 0; j < ne; j++)
        cw_add_action(sem->custom, &sem->ncustom, "CustomAction", elems[j]);
      free(elems);
      cw_add_action(sem->actions, &sem->nactions, name, 0);
    } else if (cw_is_action_key(name)) {
      cw_add_action(sem->actions, &sem->nactions, name, val);
    }
    /* unknown keys stay in props_keys only; lambdas never followed */
  }
  if (sem->password) {
    for (int i = 0; i < sem->ntexts; i++) {
      free(sem->texts[i]);
      sem->texts[i] = xstrdup("***redacted***");
    }
    if (sem->editable_text) {
      free(sem->editable_text);
      sem->editable_text = xstrdup("***redacted***");
    }
  }
  for (int i = 0; i < sem->ntexts; i++) cw_mask_sensitive(&sem->texts[i]);
  for (int i = 0; i < sem->ndescs; i++) cw_mask_sensitive(&sem->descs[i]);
  cw_mask_sensitive(&sem->editable_text);
  cw_mask_sensitive(&sem->state_desc);
  cw_mask_sensitive(&sem->pane_title);
  cw_mask_sensitive(&sem->error);
  return sem;
}
static void cw_sem_free(CwSem *sem) {
  if (!sem || --sem->refcount > 0) return;
  for (int i = 0; i < sem->nprops; i++) free(sem->props[i]);
  for (int i = 0; i < sem->ntexts; i++) free(sem->texts[i]);
  for (int i = 0; i < sem->ndescs; i++) free(sem->descs[i]);
  for (int i = 0; i < sem->nactions; i++) {
    free(sem->actions[i].name); free(sem->actions[i].label);
    free(sem->actions[i].cls);
  }
  for (int i = 0; i < sem->ncustom; i++) {
    free(sem->custom[i].name); free(sem->custom[i].label);
    free(sem->custom[i].cls);
  }
  for (int i = 0; i < sem->nscroll; i++) free(sem->scroll_ranges[i]);
  free(sem->test_tag); free(sem->editable_text); free(sem->state_desc);
  free(sem->pane_title); free(sem->error); free(sem->role);
  free(sem->toggleable); free(sem->live_region); free(sem->ime_action);
  free(sem->text_sel_range);
  free(sem);
}
/* Shared semantics configs are parsed once per walk (refcounted). */
static CwSem *cw_semantics_for(CwCtx *ctx, uint64_t cfg) {
  for (int i = 0; i < ctx->ncfg_seen; i++) {
    if (ctx->cfg_seen[i] == cfg) {
      if (ctx->cfg_sems[i]) ctx->cfg_sems[i]->refcount++;
      return ctx->cfg_sems[i];
    }
  }
  ctx->cfg_total++;
  CwSem *sem = cw_parse_semantics(cfg, ctx);
  if (sem) ctx->cfg_fetched++;
  if (ctx->ncfg_seen >= ctx->capcfg_seen) {
    int nc = ctx->capcfg_seen ? ctx->capcfg_seen * 2 : 64;
    uint64_t *na = (uint64_t *)realloc(ctx->cfg_seen,
                                       sizeof(uint64_t) * (size_t)nc);
    if (!na) return sem; /* uncached: still correct */
    ctx->cfg_seen = na;
    CwSem **ns = (CwSem **)realloc(ctx->cfg_sems,
                                   sizeof(CwSem *) * (size_t)nc);
    if (!ns) return sem; /* cfg_seen capacity grew; cap not raised */
    ctx->cfg_sems = ns;
    ctx->capcfg_seen = nc;
  }
  ctx->cfg_seen[ctx->ncfg_seen] = cfg;
  ctx->cfg_sems[ctx->ncfg_seen] = sem;
  ctx->ncfg_seen++;
  if (sem) sem->refcount++; /* cache holds one, caller holds one */
  return sem;
}

/* ---- LayoutNode children / geometry ---- */
/* MutableVector content+size, unwrapping one holder level
 * (MutableVectorWithMutationTracking.vector and friends). Only
 * slots below size count: stale refs past size are not children. */
static int cw_vector_refs(uint64_t addr, uint64_t **out, int depth,
                          CwCtx *ctx) {
  *out = NULL;
  if (!addr || depth > 2) return 0;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return 0;
  if (is_array_class(ci)) {
    int32_t len = 0;
    if (!array_length(addr, &len) || len <= 0) return 0;
    int cap = len > CW_MAX_CHILDREN ? CW_MAX_CHILDREN : len;
    if (len > CW_MAX_CHILDREN) cw_degrade(ctx, "child_cap");
    uint64_t *arr = (uint64_t *)malloc(sizeof(uint64_t) * (size_t)cap);
    if (!arr) return 0;
    int n = 0;
    for (int i = 0; i < cap; i++) {
      uint64_t e = 0;
      array_ref_at(addr, i, &e);
      if (e) arr[n++] = e;
    }
    *out = arr;
    return n;
  }
  uint64_t content = 0;
  if (cw_ref_field(addr, ci, "content", &content)) {
    ClassInfo *cci = obj_class(content);
    if (cci && is_array_class(cci)) {
      int32_t len = 0, size = -1;
      array_length(content, &len);
      get_int_field(addr, ci, "size", &size);
      int limit = len;
      if (size >= 0 && size < limit) limit = size;
      if (limit > CW_MAX_CHILDREN) {
        cw_degrade(ctx, "child_cap");
        limit = CW_MAX_CHILDREN;
      }
      if (limit <= 0) return 0;
      uint64_t *arr = (uint64_t *)malloc(sizeof(uint64_t) * (size_t)limit);
      if (!arr) return 0;
      int n = 0;
      for (int i = 0; i < limit; i++) {
        uint64_t e = 0;
        array_ref_at(content, i, &e);
        if (e) arr[n++] = e;
      }
      *out = arr;
      return n;
    }
  }
  /* wrapper: first ref field (deterministic hierarchy order) whose
   * value holds a vector */
  ClassInfo *chain[64];
  int nchain = hierarchy(ci, chain, 64);
  int scanned = 0;
  for (int i = 0; i < nchain && scanned < 64; i++) {
    load_fields(chain[i]);
    for (int j = 0; j < chain[i]->nfields && scanned < 64; j++) {
      FieldInfo *f = &chain[i]->fields[j];
      if (f->is_static || !type_is_ref(f->type)) continue;
      scanned++;
      uint64_t inner = 0;
      if (!rd_ref(addr + f->offset, &inner) || !inner || inner == addr)
        continue;
      int n = cw_vector_refs(inner, out, depth + 1, ctx);
      if (n > 0) return n;
    }
  }
  return 0;
}
static int cw_children(uint64_t addr, ClassInfo *ci, uint64_t **out,
                       CwCtx *ctx) {
  static const char *const names[] = {
    "_zSortedChildren", "_foldedChildren", "_unfoldedChildren", NULL
  };
  *out = NULL;
  for (int i = 0; names[i]; i++) {
    uint64_t vec = 0;
    if (!cw_ref_field(addr, ci, names[i], &vec)) continue;
    int n = cw_vector_refs(vec, out, 0, ctx);
    if (n > 0) return n;
    free(*out);
    *out = NULL;
  }
  return 0;
}
static void cw_geometry(uint64_t addr, ClassInfo *ci, CwNode *node,
                        int *off_x, int *off_y, int *has_off) {
  *off_x = *off_y = 0;
  *has_off = 0;
  node->bounds_source = "";
  int64_t packed = 0;
  int hi = 0, lo = 0;
  if (cw_long_field(addr, ci, "lastSize", &packed) &&
      cw_unpack_packed(packed, &hi, &lo) && (hi > 0 || lo > 0)) {
    node->size_w = hi;
    node->size_h = lo;
    node->has_size = 1;
  }
  if (cw_long_field(addr, ci, "lastOffsetFromParent", &packed) &&
      cw_unpack_packed(packed, &hi, &lo)) {
    *off_x = hi;
    *off_y = lo;
    *has_off = 1;
  }
  if (node->has_size || *has_off) node->bounds_source = "layout_node";
  if (node->has_size && *has_off) return;
  /* older Compose (Coolapk): measure delegate geometry */
  uint64_t delegate = 0, mp = 0;
  if (!cw_ref_field(addr, ci, "layoutDelegate", &delegate)) return;
  ClassInfo *dci = obj_class(delegate);
  if (!dci || !cw_ref_field(delegate, dci, "measurePassDelegate", &mp))
    return;
  ClassInfo *mci = obj_class(mp);
  if (!mci) return;
  int contributed = 0;
  if (!node->has_size) {
    int32_t w = 0, h = 0;
    if (get_int_field(mp, mci, "width", &w) &&
        get_int_field(mp, mci, "height", &h) && (w > 0 || h > 0)) {
      node->size_w = w;
      node->size_h = h;
      node->has_size = 1;
      contributed = 1;
    } else if (cw_long_field(mp, mci, "measuredSize", &packed) &&
               cw_unpack_packed(packed, &hi, &lo) && (hi > 0 || lo > 0)) {
      node->size_w = hi;
      node->size_h = lo;
      node->has_size = 1;
      contributed = 1;
    }
  }
  if (!*has_off) {
    if ((cw_long_field(mp, mci, "lastPosition", &packed) ||
         cw_long_field(mp, mci, "placeOuterCoordinatorPosition", &packed)) &&
        cw_unpack_packed(packed, &hi, &lo)) {
      *off_x = hi;
      *off_y = lo;
      *has_off = 1;
      contributed = 1;
    }
  }
  if (contributed && !node->bounds_source[0])
    node->bounds_source = "measure_delegate";
}

/* ---- ACV root resolution ---- */
static void cw_resolve_acv(uint64_t acv, CwRoot *root) {
  root->acv = acv;
  root->error = "";
  if (!acv || !addr_readable(acv)) {
    root->unreadable = 1;
    root->error = "unreadable";
    return;
  }
  ClassInfo *ci = obj_class(acv);
  if (!ci) {
    root->unreadable = 1;
    root->error = "unreadable";
    return;
  }
  if (!ends_with(ci->name, "platform.AndroidComposeView")) {
    /* stale GC-moved ref now points at another object: never walk it */
    root->unreadable = 1;
    root->error = "acv_class_mismatch";
    return;
  }
  cw_ref_field(acv, ci, "root", &root->root);
  cw_ref_field(acv, ci, "semanticsOwner", &root->owner);
  if (!root->root && !root->owner) {
    /* renamed-field fallback: any field whose declared type or
     * value class is LayoutNode / SemanticsOwner, under any name */
    ClassInfo *chain[64];
    int nchain = hierarchy(ci, chain, 64);
    int scanned = 0;
    for (int i = 0; i < nchain && scanned < 2048; i++) {
      load_fields(chain[i]);
      for (int j = 0; j < chain[i]->nfields && scanned < 2048; j++) {
        FieldInfo *f = &chain[i]->fields[j];
        if (f->is_static || !type_is_ref(f->type)) continue;
        scanned++;
        uint64_t v = 0;
        rd_ref(acv + f->offset, &v);
        ClassInfo *vci = v ? obj_class(v) : NULL;
        int is_owner = ends_with(f->type, "semantics/SemanticsOwner;") ||
                       (vci && ends_with(vci->name, "semantics.SemanticsOwner"));
        int is_layout = ends_with(f->type, "node/LayoutNode;") ||
                        (vci && ends_with(vci->name, "node.LayoutNode"));
        if (is_owner && v && !root->owner) root->owner = v;
        if (is_layout && v && !root->root) root->root = v;
      }
    }
  }
  if (!root->root && root->owner) {
    ClassInfo *oci = obj_class(root->owner);
    if (oci) cw_ref_field(root->owner, oci, "rootNode", &root->root);
  }
  root->obfuscated = !root->root && !root->owner;
}

/* ---- node emission (compact: empty fields omitted) ---- */
static void cw_emit_str_list(StrBuf *b, const char *key, char **items,
                             int n) {
  if (n <= 0) return;
  sb_addf(b, ",\"%s\":[", key);
  for (int i = 0; i < n; i++) {
    if (i) sb_add(b, ",");
    sb_json_str(b, items[i]);
  }
  sb_add(b, "]");
}
static void cw_emit_node(StrBuf *b, CwNode *node) {
  sb_add(b, "{\"ref\":");
  emit_ref(b, node->addr);
  if (node->parent) {
    sb_add(b, ",\"parent_ref\":");
    emit_ref(b, node->parent);
  }
  sb_add(b, ",\"child_refs\":[");
  for (int i = 0; i < node->nchildren; i++) {
    if (i) sb_add(b, ",");
    emit_ref(b, node->children[i]);
  }
  sb_addf(b, "],\"root_index\":%d,\"depth\":%d,\"path\":",
          node->root_index, node->depth);
  sb_json_str(b, node->path);
  if (node->has_sem_id) sb_addf(b, ",\"semantics_id\":%d", node->sem_id);
  sb_addf(b, ",\"has_semantics\":%s", node->sem ? "true" : "false");
  if (node->has_bounds)
    sb_addf(b, ",\"bounds_raw\":\"[%d,%d][%d,%d]\"", node->bounds[0],
            node->bounds[1], node->bounds[2], node->bounds[3]);
  else if (node->has_size)
    sb_addf(b, ",\"size\":[%d,%d]", node->size_w, node->size_h);
  if (node->bounds_source[0]) {
    sb_add(b, ",\"bounds_source\":");
    sb_json_str(b, node->bounds_source);
    sb_addf(b, ",\"bounds_confidence\":\"%s\"",
            node->bounds_low ? "low" : "medium");
  }
  CwSem *sem = node->sem;
  if (!sem) { sb_add(b, "}"); return; }
  if (sem->merge) sb_add(b, ",\"merge_descendants\":true");
  if (sem->clear) sb_add(b, ",\"clear_semantics\":true");
  cw_emit_str_list(b, "props_keys", sem->props, sem->nprops);
  if (sem->test_tag) {
    sb_add(b, ",\"test_tag\":");
    sb_json_str(b, sem->test_tag);
  }
  cw_emit_str_list(b, "texts", sem->texts, sem->ntexts);
  cw_emit_str_list(b, "content_descriptions", sem->descs, sem->ndescs);
  if (sem->editable_text) {
    sb_add(b, ",\"editable_text\":");
    sb_json_str(b, sem->editable_text);
  }
  if (sem->state_desc) {
    sb_add(b, ",\"state_description\":");
    sb_json_str(b, sem->state_desc);
  }
  if (sem->pane_title) {
    sb_add(b, ",\"pane_title\":");
    sb_json_str(b, sem->pane_title);
  }
  if (sem->error) {
    sb_add(b, ",\"error\":");
    sb_json_str(b, sem->error);
  }
  if (sem->has_role && sem->role) {
    sb_add(b, ",\"role\":");
    sb_json_str(b, sem->role);
    sb_addf(b, ",\"role_value\":%d", sem->role_value);
  }
  if (sem->nactions > 0) {
    sb_add(b, ",\"actions\":[");
    for (int i = 0; i < sem->nactions; i++) {
      if (i) sb_add(b, ",");
      sb_json_str(b, sem->actions[i].name);
    }
    sb_add(b, "]");
    int any_detail = 0;
    for (int i = 0; i < sem->nactions; i++)
      if (sem->actions[i].label || sem->actions[i].cls) any_detail = 1;
    if (any_detail) {
      sb_add(b, ",\"action_details\":[");
      int first = 1;
      for (int i = 0; i < sem->nactions; i++) {
        CwAction *a = &sem->actions[i];
        if (!a->label && !a->cls) continue;
        if (!first) sb_add(b, ",");
        first = 0;
        sb_add(b, "{\"name\":");
        sb_json_str(b, a->name);
        if (a->label) {
          sb_add(b, ",\"label\":");
          sb_json_str(b, a->label);
        }
        if (a->cls) {
          sb_add(b, ",\"class\":");
          sb_json_str(b, a->cls);
        }
        sb_add(b, "}");
      }
      sb_add(b, "]");
    }
  }
  if (sem->ncustom > 0) {
    sb_add(b, ",\"custom_actions\":[");
    int first = 1;
    for (int i = 0; i < sem->ncustom; i++) {
      if (!sem->custom[i].label) continue;
      if (!first) sb_add(b, ",");
      first = 0;
      sb_json_str(b, sem->custom[i].label);
    }
    sb_add(b, "]");
  }
  if (sem->has_selected)
    sb_addf(b, ",\"selected\":%s", sem->selected ? "true" : "false");
  if (sem->has_focused)
    sb_addf(b, ",\"focused\":%s", sem->focused ? "true" : "false");
  if (sem->disabled) sb_add(b, ",\"disabled\":true");
  if (sem->heading) sb_add(b, ",\"heading\":true");
  if (sem->password) sb_add(b, ",\"password\":true");
  if (sem->editable) sb_add(b, ",\"editable\":true");
  if (sem->selectable_group) sb_add(b, ",\"selectable_group\":true");
  if (sem->is_container) sb_add(b, ",\"is_container\":true");
  if (sem->is_dialog) sb_add(b, ",\"is_dialog\":true");
  if (sem->is_popup) sb_add(b, ",\"is_popup\":true");
  if (sem->hide_a11y) sb_add(b, ",\"hide_from_accessibility\":true");
  if (sem->invisible) sb_add(b, ",\"invisible_to_user\":true");
  if (sem->toggleable) {
    sb_add(b, ",\"toggleable_state\":");
    sb_json_str(b, sem->toggleable);
  }
  if (sem->coll_flags) {
    sb_add(b, ",\"collection\":{");
    int first = 1;
    if (sem->coll_flags & 1) {
      sb_addf(b, "\"rows\":%d", sem->coll_rows);
      first = 0;
    }
    if (sem->coll_flags & 2)
      sb_addf(b, "%s\"cols\":%d", first ? "" : ",", sem->coll_cols);
    sb_add(b, "}");
  }
  if (sem->item_flags) {
    sb_add(b, ",\"collection_item\":{");
    int first = 1;
    struct { int flag, val; const char *key; } parts[] = {
      {1, sem->item_row, "row"}, {2, sem->item_col, "col"},
      {4, sem->item_rspan, "row_span"}, {8, sem->item_cspan, "col_span"},
    };
    for (int i = 0; i < 4; i++) {
      if (!(sem->item_flags & parts[i].flag)) continue;
      sb_addf(b, "%s\"%s\":%d", first ? "" : ",", parts[i].key,
              parts[i].val);
      first = 0;
    }
    if (sem->item_flags & 16)
      sb_addf(b, "%s\"selected\":%s", first ? "" : ",",
              sem->item_selected ? "true" : "false");
    sb_add(b, "}");
  }
  if (sem->prog_flags) {
    sb_add(b, ",\"progress\":{");
    int first = 1;
    if (sem->prog_flags & 1) {
      sb_add(b, "\"current\":");
      emit_double(b, sem->prog_cur);
      first = 0;
    }
    if (sem->prog_flags & 2) {
      sb_addf(b, "%s\"min\":", first ? "" : ",");
      emit_double(b, sem->prog_min);
      first = 0;
    }
    if (sem->prog_flags & 4) {
      sb_addf(b, "%s\"max\":", first ? "" : ",");
      emit_double(b, sem->prog_max);
      first = 0;
    }
    if (sem->prog_flags & 8)
      sb_addf(b, "%s\"steps\":%d", first ? "" : ",", sem->prog_steps);
    sb_add(b, "}");
  }
  cw_emit_str_list(b, "scroll_ranges", sem->scroll_ranges, sem->nscroll);
  if (sem->has_traversal) {
    sb_add(b, ",\"traversal_index\":");
    emit_double(b, sem->traversal);
  }
  if (sem->live_region) {
    sb_add(b, ",\"live_region\":");
    sb_json_str(b, sem->live_region);
  }
  if (sem->ime_action) {
    sb_add(b, ",\"ime_action\":");
    sb_json_str(b, sem->ime_action);
  }
  if (sem->has_max_text_len)
    sb_addf(b, ",\"max_text_length\":%d", sem->max_text_len);
  if (sem->text_sel_range) {
    sb_add(b, ",\"text_selection_range\":");
    sb_json_str(b, sem->text_sel_range);
  }
  sb_add(b, "}");
}

typedef struct {
  uint64_t addr, parent;
  int root_index, depth;
  char *path;
  int parent_acc_x, parent_acc_y, parent_ok;
} CwQueueItem;

static void mode_compose_walk(JVal *req, StrBuf *out) {
  int64_t walk_start = now_ms();
  CwRoot roots[CW_MAX_ROOTS];
  memset(roots, 0, sizeof(roots));
  int nroots = 0;
  JVal *refs = jget(req, "acv_refs");
  JVal *bounds = jget(req, "acv_bounds");
  int acv_capped = refs && refs->type == J_ARR && refs->n > CW_MAX_ROOTS;
  if (refs && refs->type == J_ARR) {
    for (int i = 0; i < refs->n && nroots < CW_MAX_ROOTS; i++) {
      JVal *r = refs->items[i];
      uint64_t addr = 0;
      char err[192];
      int ok = 0;
      if (r && r->type == J_STR) ok = parse_ref_str(r->str, &addr, err, sizeof(err));
      else if (r && r->type == J_NUM) { addr = untag((uint64_t)(long long)r->num); ok = 1; }
      CwRoot *root = &roots[nroots];
      if (!ok) {
        root->unreadable = 1;
        root->error = "bad_ref";
      } else {
        root->acv = addr;
      }
      if (bounds && bounds->type == J_ARR && i < bounds->n) {
        JVal *b = bounds->items[i];
        if (b && b->type == J_ARR && b->n >= 4) {
          int all_num = 1;
          for (int k = 0; k < 4; k++) {
            if (!b->items[k] || b->items[k]->type != J_NUM) all_num = 0;
            else root->bounds[k] = (int)b->items[k]->num;
          }
          root->has_bounds = all_num;
        }
      }
      nroots++;
    }
  } else {
    uint64_t addr = 0;
    char err[192];
    if (request_ref(req, &addr, err, sizeof(err))) {
      roots[0].acv = addr;
      nroots = 1;
    }
  }
  CwCtx ctx;
  memset(&ctx, 0, sizeof(ctx));
  ctx.max_nodes = clampi((int)jll(req, "max_nodes",
                                  jll(req, "limit", 500)), 1, 1000);
  ctx.max_depth = clampi((int)jll(req, "max_depth", 48), 1, 128);
  /* explicit budget_ms is a soft deadline for partial return;
   * absent = hard deadline only, explicit 0 = zero budget */
  long long budget_ms = jll(req, "budget_ms", 0);
  ctx.budget_deadline_ms = G.deadline_ms;
  if (jget(req, "budget_ms")) {
    int64_t soft = walk_start + (int64_t)budget_ms;
    if (soft < ctx.budget_deadline_ms) ctx.budget_deadline_ms = soft;
  }
  int visited_cap = 1024;
  while (visited_cap < ctx.max_nodes * 4) visited_cap *= 2;
  ctx.visited_cap = visited_cap;
  ctx.visited = (uint64_t *)calloc((size_t)visited_cap, sizeof(uint64_t));
  if (!ctx.visited) {
    emit_error(out, "compose_walk", "out_of_memory", "visited set alloc failed");
    return;
  }
  if (acv_capped) cw_degrade(&ctx, "acv_cap");
  int any_root = 0, any_obfuscated = 0;
  for (int i = 0; i < nroots; i++) {
    if (!roots[i].unreadable) cw_resolve_acv(roots[i].acv, &roots[i]);
    if (roots[i].root) any_root = 1;
    if (roots[i].obfuscated) any_obfuscated = 1;
    if (roots[i].unreadable) cw_degrade(&ctx, "root_unreadable");
  }
  if (any_obfuscated) cw_degrade(&ctx, "obfuscated");
  /* BFS (same node order as the daemon's legacy level walk) */
  CwQueueItem *queue = NULL;
  int qhead = 0, qtail = 0, qcap = 0;
  int queue_cap = ctx.max_nodes * 2 + 64;
  for (int i = 0; i < nroots; i++) {
    if (!roots[i].root) continue;
    if (!cw_visited_add(&ctx, roots[i].root)) continue;
    if (qtail >= qcap) {
      qcap = qcap ? qcap * 2 : 64;
      queue = (CwQueueItem *)realloc(queue, sizeof(CwQueueItem) * (size_t)qcap);
      if (!queue) { cw_degrade(&ctx, "out_of_memory"); break; }
    }
    CwQueueItem *item = &queue[qtail++];
    memset(item, 0, sizeof(*item));
    item->addr = roots[i].root;
    item->root_index = i;
    char path[32];
    snprintf(path, sizeof(path), "%d", i);
    item->path = xstrdup(path);
    item->parent_acc_x = roots[i].has_bounds ? roots[i].bounds[0] : 0;
    item->parent_acc_y = roots[i].has_bounds ? roots[i].bounds[1] : 0;
    item->parent_ok = 1;
  }
  while (queue && qhead < qtail) {
    if (ctx.nnodes >= ctx.max_nodes) {
      cw_degrade(&ctx, "node_cap");
      break;
    }
    if (cw_expired(&ctx)) {
      cw_degrade(&ctx, "budget_exceeded");
      break;
    }
    CwQueueItem item = queue[qhead++];
    ClassInfo *ci = obj_class(item.addr);
    if (!ci) {
      cw_degrade(&ctx, "node_unreadable");
      free(item.path);
      continue;
    }
    if (ctx.nnodes >= ctx.capnodes) {
      int nc = ctx.capnodes ? ctx.capnodes * 2 : 64;
      CwNode *nn = (CwNode *)realloc(ctx.nodes, sizeof(CwNode) * (size_t)nc);
      if (!nn) {
        cw_degrade(&ctx, "out_of_memory");
        free(item.path);
        break;
      }
      ctx.nodes = nn;
      ctx.capnodes = nc;
    }
    CwNode *node = &ctx.nodes[ctx.nnodes];
    memset(node, 0, sizeof(*node));
    node->addr = item.addr;
    node->parent = item.parent;
    node->root_index = item.root_index;
    node->depth = item.depth;
    node->path = item.path; /* ownership moves */
    int32_t sem_id = 0;
    if (get_int_field(item.addr, ci, "semanticsId", &sem_id)) {
      node->sem_id = sem_id;
      node->has_sem_id = 1;
    }
    node->nchildren = cw_children(item.addr, ci, &node->children, &ctx);
    int off_x = 0, off_y = 0, has_off = 0;
    cw_geometry(item.addr, ci, node, &off_x, &off_y, &has_off);
    int total_x = item.parent_acc_x + off_x;
    int total_y = item.parent_acc_y + off_y;
    int total_ok = has_off && item.parent_ok;
    if (total_ok && node->has_size) {
      node->bounds[0] = total_x;
      node->bounds[1] = total_y;
      node->bounds[2] = total_x + node->size_w;
      node->bounds[3] = total_y + node->size_h;
      node->has_bounds = 1;
    }
    uint64_t cfg = 0;
    if (cw_ref_field(item.addr, ci, "_semanticsConfiguration", &cfg)) {
      node->sem = cw_semantics_for(&ctx, cfg);
      if (node->sem) ctx.sem_count++;
    }
    ctx.nnodes++;
    if (item.depth + 1 > ctx.layout_levels)
      ctx.layout_levels = item.depth + 1;
    /* node pointer may move on realloc below; copy what enqueue needs */
    uint64_t *children = node->children;
    int nchildren = node->nchildren;
    for (int idx = 0; idx < nchildren; idx++) {
      uint64_t child = children[idx];
      if (item.depth + 1 > ctx.max_depth) {
        cw_degrade(&ctx, "depth_limit");
        continue;
      }
      if (!cw_visited_add(&ctx, child)) continue; /* shared subtree */
      if (qtail - qhead >= queue_cap) {
        cw_degrade(&ctx, "node_cap");
        continue;
      }
      if (qtail >= qcap) {
        int nc = qcap ? qcap * 2 : 64;
        CwQueueItem *nq = (CwQueueItem *)realloc(
            queue, sizeof(CwQueueItem) * (size_t)nc);
        if (!nq) {
          cw_degrade(&ctx, "out_of_memory");
          break;
        }
        queue = nq;
        qcap = nc;
      }
      CwQueueItem *next = &queue[qtail++];
      memset(next, 0, sizeof(*next));
      next->addr = child;
      next->parent = item.addr;
      next->root_index = item.root_index;
      next->depth = item.depth + 1;
      const char *ppath = item.path ? item.path : "";
      size_t plen = strlen(ppath) + 16;
      next->path = (char *)malloc(plen);
      if (next->path)
        snprintf(next->path, plen, "%s/%d", ppath, idx);
      next->parent_acc_x = total_x;
      next->parent_acc_y = total_y;
      next->parent_ok = total_ok;
    }
  }
  for (int i = qhead; i < qtail; i++) free(queue[i].path);
  free(queue);
  if (ctx.cfg_fetched < ctx.cfg_total) cw_degrade(&ctx, "cfg_partial");
  /* identical sibling bounds with different semantics ids signal
   * missing sibling placement (Coolapk bottom bar): low confidence
   * so tap prefers a11y-matched bounds */
  for (int i = 0; i < ctx.nnodes; i++) {
    CwNode *a = &ctx.nodes[i];
    if (!a->has_bounds || !a->parent || a->size_w <= 0 || a->size_h <= 0)
      continue;
    for (int j = i + 1; j < ctx.nnodes; j++) {
      CwNode *b = &ctx.nodes[j];
      if (!b->has_bounds || b->parent != a->parent) continue;
      if (a->has_sem_id && b->has_sem_id && a->sem_id == b->sem_id)
        continue;
      if (memcmp(a->bounds, b->bounds, sizeof(a->bounds)) == 0) {
        a->bounds_low = 1;
        b->bounds_low = 1;
      }
    }
  }
  int64_t walk_ms = now_ms() - walk_start;
  begin_ok(out, "compose_walk");
  sb_addf(out, ",\"compose_found\":%s,\"semantics_available\":%s"
               ",\"obfuscated\":%s,\"roots\":[",
          nroots > 0 ? "true" : "false", any_root ? "true" : "false",
          any_obfuscated ? "true" : "false");
  for (int i = 0; i < nroots; i++) {
    CwRoot *root = &roots[i];
    if (i) sb_add(out, ",");
    sb_addf(out, "{\"index\":%d,\"acv_ref\":", i);
    if (root->acv) emit_ref(out, root->acv);
    else sb_add(out, "null");
    sb_add(out, ",\"root_ref\":");
    if (root->root) emit_ref(out, root->root);
    else sb_add(out, "null");
    sb_add(out, ",\"semantics_owner_ref\":");
    if (root->owner) emit_ref(out, root->owner);
    else sb_add(out, "null");
    sb_addf(out, ",\"obfuscated\":%s,\"unreadable\":%s",
            root->obfuscated ? "true" : "false",
            root->unreadable ? "true" : "false");
    if (root->error[0]) {
      sb_add(out, ",\"error\":");
      sb_json_str(out, root->error);
    }
    if (root->has_bounds)
      sb_addf(out, ",\"bounds\":\"[%d,%d][%d,%d]\"", root->bounds[0],
              root->bounds[1], root->bounds[2], root->bounds[3]);
    sb_add(out, "}");
  }
  sb_add(out, "],\"nodes\":[");
  int emitted = 0;
  for (int i = 0; i < ctx.nnodes; i++) {
    /* keep room for the envelope tail so JSON stays valid */
    if (out->limit && out->len + 8192 > out->limit) {
      cw_degrade(&ctx, "output_cap");
      break;
    }
    if (emitted) sb_add(out, ",");
    cw_emit_node(out, &ctx.nodes[i]);
    emitted++;
  }
  sb_addf(out, "],\"node_count\":%d,\"layout_node_count\":%d"
               ",\"semantics_node_count\":%d,\"cfg_total\":%d"
               ",\"cfg_fetched\":%d,\"layout_levels\":%d"
               ",\"max_nodes\":%d,\"max_depth\":%d,\"budget_ms\":%lld"
               ",\"walk_ms\":%lld,\"truncated\":%s,\"degraded\":%s"
               ",\"degrade_reasons\":[",
          emitted, ctx.nnodes, ctx.sem_count, ctx.cfg_total,
          ctx.cfg_fetched, ctx.layout_levels, ctx.max_nodes,
          ctx.max_depth, budget_ms, (long long)walk_ms,
          ctx.nreasons > 0 ? "true" : "false",
          ctx.nreasons > 0 ? "true" : "false");
  for (int i = 0; i < ctx.nreasons; i++) {
    if (i) sb_add(out, ",");
    sb_json_str(out, ctx.reasons[i]);
  }
  sb_add(out, "]");
  end_ok(out);
  for (int i = 0; i < ctx.nnodes; i++) {
    free(ctx.nodes[i].path);
    free(ctx.nodes[i].children);
    cw_sem_free(ctx.nodes[i].sem);
  }
  free(ctx.nodes);
  for (int i = 0; i < ctx.ncfg_seen; i++) cw_sem_free(ctx.cfg_sems[i]);
  free(ctx.cfg_seen);
  free(ctx.cfg_sems);
  free(ctx.visited);
}

/* ------------------------------------------------------------------ */
/* Window roots + view tree                                            */
/* ------------------------------------------------------------------ */
typedef struct {
  uint64_t root_addr;   /* ViewRootImpl */
  uint64_t view_addr;
  uint64_t attrs_addr;  /* WindowManager.LayoutParams */
  int32_t display_id;
  int32_t type, flags, format, width, height;
  int32_t root_width, root_height; /* ViewRootImpl mWidth/mHeight */
  int score;
  char found_via[48];
  char title[256];
} RootInfo;

/* ---- roots discovery diagnostics -----------------------------------
 * collect_roots() must not trust a single chain (sDefault -> mRoots):
 * apps/frameworks can replace or wrap the mRoots list (observed in the
 * wild: an ArrayList subclass whose size stays 0 while mViews/mParams
 * hold the real window), the singleton can be a dead copy, and heap
 * scans surface false-positive WindowManagerGlobal/ViewRootImpl
 * lookalikes.  Discovery therefore scores candidates from several
 * independent paths and records what was tried and why candidates
 * were accepted or rejected, so callers can see the break point instead of a
 * bare count=0.  The normal consistent-mRoots path stays scan-free. */
#define RDIAG_MAX_CAND 96
typedef struct {
  uint64_t addr;
  char kind[20];      /* wmg|view_root|decor_view|window|activity_thread */
  char via[48];
  int score;
  int accepted;
  char reason[128];
} RDiagCand;
typedef struct {
  char tried[20][48];
  int ntried;
  RDiagCand cand[RDIAG_MAX_CAND];
  int ncand, cand_overflow, rejected;
  int fallback_used, heap_scanned;
  ScanStats scan;
  long roots_size, views_size, params_size, windowless_size;
  char roots_list_class[160];
  int wmg_score, inconsistent;
  char source[64];
} RootsDiag;
static RootsDiag g_rdiag;
static void rdiag_reset(void) {
  memset(&g_rdiag, 0, sizeof(g_rdiag));
  g_rdiag.roots_size = g_rdiag.views_size = -1;
  g_rdiag.params_size = g_rdiag.windowless_size = -1;
  snprintf(g_rdiag.source, sizeof(g_rdiag.source), "none");
}
static void rdiag_tried(const char *name) {
  for (int i = 0; i < g_rdiag.ntried; i++)
    if (strcmp(g_rdiag.tried[i], name) == 0) return;
  if (g_rdiag.ntried < 20)
    snprintf(g_rdiag.tried[g_rdiag.ntried++], 48, "%s", name);
}
static void rdiag_cand(uint64_t addr, const char *kind, const char *via,
                       int score, int accepted, const char *reason) {
  if (!accepted) g_rdiag.rejected++;
  if (g_rdiag.ncand >= RDIAG_MAX_CAND) { g_rdiag.cand_overflow++; return; }
  RDiagCand *c = &g_rdiag.cand[g_rdiag.ncand++];
  c->addr = addr;
  snprintf(c->kind, sizeof(c->kind), "%s", kind);
  snprintf(c->via, sizeof(c->via), "%s", via);
  c->score = score;
  c->accepted = accepted;
  snprintf(c->reason, sizeof(c->reason), "%s", reason ? reason : "");
}
static void emit_roots_diag(StrBuf *b) {
  sb_add(b, ",\"roots_diag\":{\"tried\":[");
  for (int i = 0; i < g_rdiag.ntried; i++) {
    if (i) sb_add(b, ",");
    sb_json_str(b, g_rdiag.tried[i]);
  }
  sb_addf(b, "],\"fallback_used\":%s,\"heap_scanned\":%s,"
             "\"inconsistent_lists\":%s,\"wmg_score\":%d,"
             "\"list_sizes\":{\"mRoots\":%ld,\"mViews\":%ld,\"mParams\":%ld,"
             "\"mWindowlessRoots\":%ld},\"roots_list_class\":",
          g_rdiag.fallback_used ? "true" : "false",
          g_rdiag.heap_scanned ? "true" : "false",
          g_rdiag.inconsistent ? "true" : "false", g_rdiag.wmg_score,
          g_rdiag.roots_size, g_rdiag.views_size, g_rdiag.params_size,
          g_rdiag.windowless_size);
  if (g_rdiag.roots_list_class[0]) sb_json_str(b, g_rdiag.roots_list_class);
  else sb_add(b, "null");
  sb_add(b, ",\"source\":"); sb_json_str(b, g_rdiag.source);
  sb_addf(b, ",\"rejected\":%d,\"candidates\":[", g_rdiag.rejected);
  for (int i = 0; i < g_rdiag.ncand; i++) {
    RDiagCand *c = &g_rdiag.cand[i];
    if (i) sb_add(b, ",");
    sb_add(b, "{\"ref\":"); emit_ref(b, c->addr);
    sb_add(b, ",\"addr\":"); sb_addr(b, c->addr);
    sb_add(b, ",\"kind\":"); sb_json_str(b, c->kind);
    sb_add(b, ",\"via\":"); sb_json_str(b, c->via);
    sb_addf(b, ",\"score\":%d,\"accepted\":%s,\"reason\":",
            c->score, c->accepted ? "true" : "false");
    sb_json_str(b, c->reason);
    sb_add(b, "}");
  }
  sb_addf(b, "],\"candidates_truncated\":%d,\"scan\":",
          g_rdiag.cand_overflow);
  if (g_rdiag.heap_scanned) {
    sb_add(b, "{");
    /* emit_scan_stats prefixes with a comma; build the object manually */
    sb_addf(b, "\"scanned_bytes\":%ld,\"candidates\":%ld,"
               "\"valid_objects\":%ld,\"timed_out\":%s,\"complete\":%s,"
               "\"next_cursor\":",
            g_rdiag.scan.scanned_bytes, g_rdiag.scan.candidates,
            g_rdiag.scan.valid_objects,
            g_rdiag.scan.timed_out ? "true" : "false",
            g_rdiag.scan.next_cursor ? "false" : "true");
    if (g_rdiag.scan.next_cursor) sb_addr(b, g_rdiag.scan.next_cursor);
    else sb_add(b, "null");
    sb_add(b, "}");
  } else sb_add(b, "null");
  sb_add(b, "}");
}

/* ---- small field/class helpers ------------------------------------- */
static int get_bool_field(uint64_t obj, ClassInfo *ci, const char *name,
                          int *out) {
  FieldInfo f;
  if (!find_field(ci, name, &f)) return 0;
  unsigned char v = 0;
  if (read_mem(obj + f.offset, &v, 1) != 1) return 0;
  *out = v != 0;
  return 1;
}
static int is_wmg_class(ClassInfo *ci) {
  return ci && class_is_subclass_of(ci, "android.view.WindowManagerGlobal");
}
static int is_vri_class(ClassInfo *ci) {
  return ci && class_is_subclass_of(ci, "android.view.ViewRootImpl");
}
static int is_view_class(ClassInfo *ci) {
  return ci && class_is_subclass_of(ci, "android.view.View");
}
static int is_params_class(ClassInfo *ci) {
  return ci && class_is_subclass_of(
                   ci, "android.view.WindowManager$LayoutParams");
}
static int display_id_of(uint64_t disp) {
  if (!disp) return -1;
  ClassInfo *dc = obj_class(disp);
  if (!dc || !class_is_subclass_of(dc, "android.view.Display")) return -1;
  int32_t did = -1;
  if (get_int_field(disp, dc, "mDisplayId", &did) && did >= 0 && did <= 10000)
    return did;
  return -1;
}
/* View.mAttachInfo (android.view.View$AttachInfo) or 0. */
static uint64_t attach_info_of_view(uint64_t view, ClassInfo *vc) {
  uint64_t ai = 0;
  if (!view || !vc) return 0;
  if (!get_ref_field(view, vc, "mAttachInfo", &ai) || !ai) return 0;
  ClassInfo *ac = obj_class(ai);
  if (!ac) return 0;
  uint64_t vri = 0;
  if (!get_ref_field(ai, ac, "mViewRootImpl", &vri)) return 0;
  return ai;
}

/* ---- root set with validation + dedup ------------------------------ */
typedef struct { RootInfo *items; int n, cap; } RootSet;
static void fill_root_attrs(RootInfo *ri, uint64_t attrs) {
  if (!attrs) return;
  ClassInfo *ac = obj_class(attrs);
  if (!ac || !is_params_class(ac)) return;
  ri->attrs_addr = attrs;
  get_int_field(attrs, ac, "type", &ri->type);
  get_int_field(attrs, ac, "flags", &ri->flags);
  get_int_field(attrs, ac, "format", &ri->format);
  get_int_field(attrs, ac, "width", &ri->width);
  get_int_field(attrs, ac, "height", &ri->height);
  uint64_t tref = 0;
  if (get_ref_field(attrs, ac, "title", &tref) && tref) {
    ClassInfo *tc = obj_class(tref);
    char *t = tc ? charseq_text(tref, tc, 255, NULL) : NULL;
    if (t) { snprintf(ri->title, sizeof(ri->title), "%s", t); free(t); }
  }
}
/* Validate one ViewRootImpl candidate and, when it passes, add/merge it
 * into the set.  expected_view/expected_params (0 = unknown) come from
 * the parallel mViews/mParams slot, a DecorView, or a Window, and are
 * strong evidence this root is the live one for that window.
 * Returns 1 when accepted (including merged duplicates). */
static int rootset_add(RootSet *set, uint64_t addr, const char *via,
                       int base_score, uint64_t expected_view,
                       uint64_t expected_params) {
  char reason[128] = "";
  RootInfo ri;
  memset(&ri, 0, sizeof(ri));
  ri.root_addr = addr;
  ri.display_id = -1;
  snprintf(ri.found_via, sizeof(ri.found_via), "%s", via);
  int score = base_score;
  ClassInfo *rc = addr ? obj_class(addr) : NULL;
  if (!rc || !is_vri_class(rc)) {
    rdiag_cand(addr, "view_root", via, score, 0,
               rc ? "not_view_root_impl_class" : "class_unresolvable");
    return 0;
  }
  score += class_is(rc, "android.view.ViewRootImpl") ? 20 : 12;
  uint64_t view = 0, attrs = 0, disp = 0, ai = 0;
  get_ref_field(addr, rc, "mView", &view);
  get_ref_field(addr, rc, "mWindowAttributes", &attrs);
  get_ref_field(addr, rc, "mDisplay", &disp);
  get_ref_field(addr, rc, "mAttachInfo", &ai);
  ClassInfo *vc = view ? obj_class(view) : NULL;
  if (!view) {
    rdiag_cand(addr, "view_root", via, score, 0, "mView_null_dead_root");
    return 0;
  }
  if (!vc || !is_view_class(vc)) {
    rdiag_cand(addr, "view_root", via, score, 0, "mView_not_a_view");
    return 0;
  }
  score += 20;
  ri.view_addr = view;
  if (expected_view) {
    if (expected_view == view) score += 30;
    else score -= 25; /* root belongs to a different window */
  }
  ClassInfo *ac = attrs ? obj_class(attrs) : NULL;
  if (attrs && ac && is_params_class(ac)) {
    score += 15;
    fill_root_attrs(&ri, attrs);
    if (expected_params && expected_params == attrs) score += 10;
    else if (expected_params) {
      /* VRI usually holds a copy of the mParams entry: same type/title
       * is weak positive evidence, a different type is not. */
      ClassInfo *ec = obj_class(expected_params);
      int32_t et = 0;
      if (ec && is_params_class(ec) &&
          get_int_field(expected_params, ec, "type", &et) && et == ri.type)
        score += 4;
    }
    if (ri.width < -2 || ri.width > 100000 || ri.height < -2 ||
        ri.height > 100000)
      score -= 10;
  } else if (attrs) {
    score -= 15;
    snprintf(reason, sizeof(reason), "mWindowAttributes_not_layout_params");
  } else if (expected_params) {
    fill_root_attrs(&ri, expected_params);
    if (ri.attrs_addr) score += 8;
  }
  if (!ri.title[0]) {
    uint64_t tref = 0;
    if (get_ref_field(addr, rc, "mTitle", &tref) && tref) {
      ClassInfo *tc = obj_class(tref);
      char *t = tc ? charseq_text(tref, tc, 255, NULL) : NULL;
      if (t) { snprintf(ri.title, sizeof(ri.title), "%s", t); free(t); }
    }
  }
  if (ri.title[0]) score += 3;
  /* display association: mDisplayId field (older ROMs), mDisplay, then
   * the AttachInfo of the root view / expected view. */
  int32_t did = -1;
  if (get_int_field(addr, rc, "mDisplayId", &did) && did >= 0 && did <= 10000)
    ri.display_id = did;
  if (ri.display_id < 0) ri.display_id = display_id_of(disp);
  if (ai) {
    ClassInfo *aic = obj_class(ai);
    uint64_t back = 0, root_view = 0, adisp = 0;
    if (aic) {
      get_ref_field(ai, aic, "mViewRootImpl", &back);
      get_ref_field(ai, aic, "mRootView", &root_view);
      get_ref_field(ai, aic, "mDisplay", &adisp);
    }
    if (back == addr) score += 20;
    else if (back) score -= 20; /* attach info now owned by another root */
    if (root_view == view) score += 5;
    if (ri.display_id < 0) ri.display_id = display_id_of(adisp);
  } else {
    uint64_t vai = attach_info_of_view(view, vc);
    if (vai) {
      ClassInfo *aic = obj_class(vai);
      uint64_t back = 0, adisp = 0;
      if (aic) {
        get_ref_field(vai, aic, "mViewRootImpl", &back);
        get_ref_field(vai, aic, "mDisplay", &adisp);
      }
      if (back == addr) score += 20;
      else if (back) score -= 20;
      if (ri.display_id < 0) ri.display_id = display_id_of(adisp);
    } else score -= 5; /* detached view: possibly a dying window */
  }
  if (ri.display_id >= 0) score += 10;
  int added = -1;
  if (get_bool_field(addr, rc, "mAdded", &added)) {
    if (added) score += 10;
    else score -= 25; /* removed from window manager: dead root */
  }
  int32_t rw = 0, rh = 0;
  if (get_int_field(addr, rc, "mWidth", &rw)) ri.root_width = rw;
  if (get_int_field(addr, rc, "mHeight", &rh)) ri.root_height = rh;
  if (rw > 0 && rw <= 100000 && rh > 0 && rh <= 100000) score += 5;
  ri.score = score;
  if (score < 40) {
    if (!reason[0])
      snprintf(reason, sizeof(reason), "score_below_threshold");
    rdiag_cand(addr, "view_root", via, score, 0, reason);
    return 0;
  }
  /* dedup: same root, or same view owned by a higher-scored root */
  for (int i = 0; i < set->n; i++) {
    RootInfo *old = &set->items[i];
    if (old->root_addr == addr || (view && old->view_addr == view)) {
      if (score > old->score) {
        *old = ri;
        rdiag_cand(addr, "view_root", via, score, 1,
                   "accepted_replaces_lower_score_duplicate");
      } else {
        if (old->display_id < 0 && ri.display_id >= 0)
          old->display_id = ri.display_id;
        if (!old->title[0] && ri.title[0])
          snprintf(old->title, sizeof(old->title), "%s", ri.title);
        rdiag_cand(addr, "view_root", via, score, 1,
                   "duplicate_of_accepted_root");
      }
      return 1;
    }
  }
  if (set->n >= set->cap) {
    int nc = set->cap ? set->cap * 2 : 16;
    RootInfo *ni = (RootInfo *)realloc(set->items,
                                       sizeof(RootInfo) * (size_t)nc);
    if (!ni) return 0;
    set->items = ni; set->cap = nc;
  }
  set->items[set->n++] = ri;
  rdiag_cand(addr, "view_root", via, score, 1,
             reason[0] ? reason : "validated");
  return 1;
}
/* DecorView/root-view -> mAttachInfo.mViewRootImpl. */
static int root_from_view(RootSet *set, uint64_t view, const char *via,
                          int base_score, uint64_t expected_params,
                          const char *kind) {
  ClassInfo *vc = view ? obj_class(view) : NULL;
  if (!vc || !is_view_class(vc)) {
    rdiag_cand(view, kind, via, 0, 0, "not_a_view");
    return 0;
  }
  uint64_t ai = attach_info_of_view(view, vc);
  if (!ai) {
    rdiag_cand(view, kind, via, 0, 0, "no_attach_info_detached");
    return 0;
  }
  ClassInfo *aic = obj_class(ai);
  uint64_t vri = 0;
  if (aic) get_ref_field(ai, aic, "mViewRootImpl", &vri);
  if (!vri) {
    rdiag_cand(view, kind, via, 0, 0, "attach_info_without_view_root");
    return 0;
  }
  return rootset_add(set, vri, via, base_score, view, expected_params);
}

/* ---- WindowManagerGlobal candidate scoring ------------------------- */
enum { ELEM_ROOT = 0, ELEM_VIEW = 1, ELEM_PARAMS = 2 };
typedef struct {
  uint64_t addr;
  long size;          /* -1 unknown/invalid */
  int valid;          /* is an ArrayList(-subclass) with sane storage */
  int plain;          /* exactly java.util.ArrayList */
  int valid_elems, invalid_elems;
  uint64_t *elems;    /* up to 256, caller frees */
  int nelems;
  char class_name[160];
  char reason[96];
} ListInfo;
static void eval_list(uint64_t wmg, ClassInfo *wc, const char *field,
                      int elem_kind, ListInfo *li) {
  memset(li, 0, sizeof(*li));
  li->size = -1;
  uint64_t list = 0;
  if (!get_ref_field(wmg, wc, field, &list) || !list) {
    snprintf(li->reason, sizeof(li->reason), "%s_null_or_missing", field);
    return;
  }
  li->addr = list;
  ClassInfo *lc = obj_class(list);
  if (!lc) {
    snprintf(li->reason, sizeof(li->reason), "%s_class_unresolvable", field);
    return;
  }
  snprintf(li->class_name, sizeof(li->class_name), "%.150s", lc->name);
  li->plain = class_is(lc, "java.util.ArrayList");
  if (!class_is_subclass_of(lc, "java.util.ArrayList")) {
    snprintf(li->reason, sizeof(li->reason), "%s_not_arraylist:%.60s",
             field, lc->name);
    return;
  }
  long total = -1;
  int n = coll_elements(list, lc, coll_kind(lc), 0, 256, &li->elems, &total);
  li->nelems = n > 0 ? n : 0;
  li->size = total;
  if (total < 0 || total > 4096) {
    snprintf(li->reason, sizeof(li->reason), "%s_size_insane:%ld",
             field, total);
    return;
  }
  /* storage consistency: elementData capacity must cover size */
  uint64_t data = 0;
  int32_t cap = -1;
  if (get_ref_field(list, lc, "elementData", &data) && data)
    array_length(data, &cap);
  if (total > 0 && cap < total) {
    snprintf(li->reason, sizeof(li->reason),
             "%s_element_data_smaller_than_size", field);
    return;
  }
  li->valid = 1;
  for (int i = 0; i < li->nelems; i++) {
    uint64_t e = li->elems[i];
    ClassInfo *ec = e ? obj_class(e) : NULL;
    int ok = 0;
    if (ec) {
      if (elem_kind == ELEM_ROOT) ok = is_vri_class(ec);
      else if (elem_kind == ELEM_VIEW) ok = is_view_class(ec);
      else ok = is_params_class(ec);
    }
    if (ok) li->valid_elems++; else li->invalid_elems++;
  }
  if (!li->plain)
    snprintf(li->reason, sizeof(li->reason), "%s_list_subclass:%.60s",
             field, lc->name);
}
static void list_info_free(ListInfo *li) { free(li->elems); li->elems = NULL; }

typedef struct {
  uint64_t addr;
  char via[48];
  int score;
  ListInfo roots, views, params, windowless;
  int inconsistent;
  char reason[160];
} WmgEval;
static void wmg_eval_free(WmgEval *e) {
  list_info_free(&e->roots); list_info_free(&e->views);
  list_info_free(&e->params); list_info_free(&e->windowless);
}
static void eval_wmg(uint64_t addr, const char *via, WmgEval *e) {
  memset(e, 0, sizeof(*e));
  e->addr = addr;
  snprintf(e->via, sizeof(e->via), "%s", via);
  ClassInfo *wc = addr ? obj_class(addr) : NULL;
  if (!wc || !is_wmg_class(wc)) {
    e->score = -100;
    snprintf(e->reason, sizeof(e->reason), "%s",
             wc ? "not_window_manager_global_class"
                : "class_unresolvable");
    return;
  }
  int score = class_is(wc, "android.view.WindowManagerGlobal") ? 20 : 12;
  eval_list(addr, wc, "mRoots", ELEM_ROOT, &e->roots);
  eval_list(addr, wc, "mViews", ELEM_VIEW, &e->views);
  eval_list(addr, wc, "mParams", ELEM_PARAMS, &e->params);
  eval_list(addr, wc, "mWindowlessRoots", ELEM_ROOT, &e->windowless);
  ListInfo *lists[3] = {&e->roots, &e->views, &e->params};
  for (int i = 0; i < 3; i++) {
    ListInfo *li = lists[i];
    if (li->valid) {
      score += 15;
      score += li->valid_elems > 4 ? 20 : li->valid_elems * 5;
      score -= li->invalid_elems * 10;
      if (!li->plain) score -= 5; /* wrapped/replaced list: suspect */
    } else score -= 25;
  }
  if (e->windowless.valid) score += 5;
  uint64_t lock = 0;
  if (get_ref_field(addr, wc, "mLock", &lock) && lock) score += 5;
  long rs = e->roots.valid ? e->roots.size : -1;
  long vs = e->views.valid ? e->views.size : -1;
  long ps = e->params.valid ? e->params.size : -1;
  if (rs >= 0 && vs >= 0 && ps >= 0) {
    if (rs == vs && vs == ps) score += 20;
    else {
      e->inconsistent = 1;
      score -= 30;
    }
  } else if ((vs > 0 && rs == 0) || (ps > 0 && rs == 0)) {
    e->inconsistent = 1;
    score -= 20;
  }
  e->score = score;
  snprintf(e->reason, sizeof(e->reason),
           "mRoots=%ld mViews=%ld mParams=%ld%s%s%s",
           rs, vs, ps, e->inconsistent ? " inconsistent" : "",
           e->roots.reason[0] ? " " : "", e->roots.reason);
}

/* Deep-dig a wrapped/replaced mRoots object: elementData capacity
 * beyond size, plus its own reference fields (delegate list, weak
 * refs, holder objects) up to depth 2, bounded.  Generic: no app or
 * package special-casing, only ViewRootImpl/collection shapes. */
static void roots_list_deep(RootSet *set, uint64_t list_addr) {
  rdiag_tried("wmg_mRoots_deep");
  ClassInfo *lc = obj_class(list_addr);
  if (!lc) return;
  uint64_t data = 0;
  if (get_ref_field(list_addr, lc, "elementData", &data) && data) {
    int32_t cap = 0;
    if (array_length(data, &cap) && cap > 0) {
      if (cap > 512) cap = 512;
      for (int32_t i = 0; i < cap; i++) {
        uint64_t e = 0;
        array_ref_at(data, i, &e);
        if (!e) continue;
        ClassInfo *ec = obj_class(e);
        if (ec && is_vri_class(ec))
          rootset_add(set, e, "wmg_mRoots_deep", 35, 0, 0);
      }
    }
  }
  uint64_t queue[64]; int qdepth[64]; int qn = 0, qhead = 0;
  uint64_t seen[128]; int nseen = 0;
  queue[qn] = list_addr; qdepth[qn] = 0; qn++;
  while (qhead < qn && !deadline_exceeded()) {
    uint64_t obj = queue[qhead];
    int depth = qdepth[qhead++];
    int dup = 0;
    for (int i = 0; i < nseen; i++) if (seen[i] == obj) dup = 1;
    if (dup) continue;
    if (nseen < 128) seen[nseen++] = obj;
    ClassInfo *oc = obj_class(obj);
    if (!oc) continue;
    ClassInfo *chain[64];
    int nchain = hierarchy(oc, chain, 64);
    int fields_seen = 0;
    for (int i = 0; i < nchain && fields_seen < 64; i++) {
      load_fields(chain[i]);
      for (int j = 0; j < chain[i]->nfields && fields_seen < 64; j++) {
        FieldInfo *f = &chain[i]->fields[j];
        if (f->is_static || !type_is_ref(f->type)) continue;
        if (strncmp(f->name, "shadow$_", 8) == 0) continue;
        if (strcmp(f->name, "elementData") == 0) continue;
        fields_seen++;
        uint64_t v = 0;
        if (!rd_ref(obj + f->offset, &v) || !v || v == obj) continue;
        ClassInfo *vc = obj_class(v);
        if (!vc) continue;
        if (is_vri_class(vc)) {
          rootset_add(set, v, "wmg_mRoots_deep", 35, 0, 0);
          continue;
        }
        if (is_view_class(vc) ||
            class_is_subclass_of(vc, "android.view.Window") ||
            class_is_subclass_of(vc, "android.content.Context"))
          continue; /* do not wander into view/context graphs */
        int kind = coll_kind(vc);
        if (kind != COL_NONE && kind != COL_ARRAY) {
          uint64_t *elems = NULL; long total = -1;
          int n = coll_elements(v, vc, kind, 0, 256, &elems, &total);
          for (int k = 0; k < n; k++) {
            if (!elems[k]) continue;
            ClassInfo *ec = obj_class(elems[k]);
            if (ec && is_vri_class(ec))
              rootset_add(set, elems[k], "wmg_mRoots_deep", 35, 0, 0);
            else if (ec && depth < 2 && qn < 64 &&
                     !is_view_class(ec)) {
              queue[qn] = elems[k]; qdepth[qn] = depth + 1; qn++;
            }
          }
          free(elems);
          continue;
        }
        if (is_array_class(vc)) {
          int32_t alen = 0;
          if (array_length(v, &alen) && alen > 0 && alen <= 512)
            for (int32_t k = 0; k < alen; k++) {
              uint64_t e = 0;
              array_ref_at(v, k, &e);
              if (!e) continue;
              ClassInfo *ec = obj_class(e);
              if (ec && is_vri_class(ec))
                rootset_add(set, e, "wmg_mRoots_deep", 35, 0, 0);
            }
          continue;
        }
        if (depth < 2 && qn < 64) {
          queue[qn] = v; qdepth[qn] = depth + 1; qn++;
        }
      }
    }
  }
}

/* Process one scored WMG: mRoots first, windowless roots, then (only
 * when the parallel lists disagree with what mRoots yielded) the
 * mRoots deep-dig and the mViews -> AttachInfo chain.  Returns the
 * expected window count from mViews/mParams (-1 when unknown). */
static long process_wmg(RootSet *set, WmgEval *e, int allow_recovery) {
  long expected = -1;
  if (e->views.valid) expected = e->views.size;
  if (e->params.valid && e->params.size > expected)
    expected = e->params.size;
  rdiag_tried("wmg_mRoots");
  int before = set->n;
  if (e->roots.valid)
    for (int i = 0; i < e->roots.nelems; i++) {
      if (!e->roots.elems[i]) continue;
      uint64_t ev = (e->views.valid && i < e->views.nelems)
                        ? e->views.elems[i] : 0;
      uint64_t ep = (e->params.valid && i < e->params.nelems)
                        ? e->params.elems[i] : 0;
      rootset_add(set, e->roots.elems[i], "wmg_mRoots", 50, ev, ep);
    }
  if (e->windowless.valid && e->windowless.nelems > 0) {
    rdiag_tried("wmg_mWindowlessRoots");
    for (int i = 0; i < e->windowless.nelems; i++)
      if (e->windowless.elems[i])
        rootset_add(set, e->windowless.elems[i],
                    "wmg_mWindowlessRoots", 40, 0, 0);
  }
  int got = set->n - before;
  int need_recovery = allow_recovery &&
      (e->inconsistent || !e->roots.valid ||
       (expected > 0 && got < expected));
  if (!need_recovery) return expected;
  g_rdiag.fallback_used = 1;
  if (e->roots.addr) roots_list_deep(set, e->roots.addr);
  if (e->views.valid && e->views.nelems > 0) {
    rdiag_tried("wmg_mViews_attach_info");
    for (int i = 0; i < e->views.nelems; i++) {
      if (!e->views.elems[i]) continue;
      uint64_t ep = (e->params.valid && i < e->params.nelems)
                        ? e->params.elems[i] : 0;
      root_from_view(set, e->views.elems[i],
                     "wmg_mViews_attach_info", 50, ep, "decor_view");
    }
  }
  return expected;
}

/* ---- ActivityThread / Window paths --------------------------------- */
static int process_window(RootSet *set, uint64_t window, const char *via,
                          int base_score) {
  ClassInfo *wc = window ? obj_class(window) : NULL;
  if (!wc || !class_is_subclass_of(wc, "android.view.Window")) {
    rdiag_cand(window, "window", via, 0, 0, "not_a_window");
    return 0;
  }
  uint64_t decor = 0, attrs = 0;
  get_ref_field(window, wc, "mDecor", &decor);
  get_ref_field(window, wc, "mWindowAttributes", &attrs);
  if (!decor) {
    rdiag_cand(window, "window", via, 0, 0, "window_without_decor");
    return 0;
  }
  return root_from_view(set, decor, via, base_score, attrs, "decor_view");
}
static void process_activity_thread(RootSet *set, uint64_t at) {
  rdiag_tried("activity_thread");
  ClassInfo *ac = obj_class(at);
  if (!ac || !class_is(ac, "android.app.ActivityThread")) {
    rdiag_cand(at, "activity_thread", "heap_scan", 0, 0,
               "not_activity_thread_class");
    return;
  }
  uint64_t activities = 0;
  get_ref_field(at, ac, "mActivities", &activities);
  if (!activities) {
    rdiag_cand(at, "activity_thread", "heap_scan", 0, 0,
               "mActivities_null");
    return;
  }
  ClassInfo *mc = obj_class(activities);
  uint64_t records[64]; int nrecords = 0;
  if (mc && (class_is_subclass_of(mc, "android.util.ArrayMap") ||
             ends_with(mc->name, "ArrayMap"))) {
    uint64_t arr = 0; int32_t msize = 0;
    get_ref_field(activities, mc, "mArray", &arr);
    get_int_field(activities, mc, "mSize", &msize);
    int32_t alen = 0;
    if (arr) array_length(arr, &alen);
    if (msize < 0 || msize > 4096) msize = alen / 2;
    for (int32_t i = 0; i < msize && nrecords < 64; i++) {
      uint64_t v = 0;
      if (arr && 2 * i + 1 < alen) array_ref_at(arr, 2 * i + 1, &v);
      if (v) records[nrecords++] = v;
    }
  } else if (mc) {
    uint64_t *elems = NULL; long total = -1;
    int n = coll_elements(activities, mc, coll_kind(mc), 0, 64,
                          &elems, &total);
    for (int i = 0; i < n && nrecords < 64; i++) {
      if (!elems[i]) continue;
      ClassInfo *ec = obj_class(elems[i]);
      uint64_t v = 0;
      if (ec && get_ref_field(elems[i], ec, "value", &v) && v)
        records[nrecords++] = v;
      else records[nrecords++] = elems[i];
    }
    free(elems);
  }
  int accepted = 0;
  for (int i = 0; i < nrecords; i++) {
    ClassInfo *rc = obj_class(records[i]);
    if (!rc) continue;
    uint64_t activity = 0, window = 0;
    get_ref_field(records[i], rc, "activity", &activity);
    get_ref_field(records[i], rc, "window", &window);
    if (!window && activity) {
      ClassInfo *actc = obj_class(activity);
      if (actc) get_ref_field(activity, actc, "mWindow", &window);
    }
    if (window)
      accepted += process_window(set, window,
                                 "activity_thread_window", 45);
  }
  char reason[128];
  snprintf(reason, sizeof(reason), "activities=%d roots_accepted=%d",
           nrecords, accepted);
  rdiag_cand(at, "activity_thread", "heap_scan", accepted ? 60 : 10,
             accepted > 0, reason);
}

/* ---- heap fallback scan (single pass, bounded) --------------------- */
typedef struct {
  uint64_t wmg[16]; int nwmg;
  uint64_t vri[64]; int nvri;
  uint64_t decor[64]; int ndecor;
  uint64_t window[32]; int nwindow;
  uint64_t at[8]; int nat;
} HeapCands;
static int heap_cand_cb(uint64_t addr, uint64_t klass, ClassInfo *ci,
                        void *user) {
  (void)klass;
  HeapCands *h = (HeapCands *)user;
  const char *n = ci->name;
  /* cheap name gate first: this runs for every valid heap object */
  if (strcmp(n, "android.view.WindowManagerGlobal") == 0) {
    if (h->nwmg < 16) h->wmg[h->nwmg++] = addr;
  } else if (strstr(n, "ViewRootImpl") && is_vri_class(ci)) {
    if (h->nvri < 64) h->vri[h->nvri++] = addr;
  } else if (ends_with(n, "DecorView") && is_view_class(ci)) {
    if (h->ndecor < 64) h->decor[h->ndecor++] = addr;
  } else if (strcmp(n, "android.app.ActivityThread") == 0) {
    if (h->nat < 8) h->at[h->nat++] = addr;
  } else if (ends_with(n, "PhoneWindow") &&
             class_is_subclass_of(ci, "android.view.Window")) {
    if (h->nwindow < 32) h->window[h->nwindow++] = addr;
  }
  return !(h->nwmg >= 16 && h->nvri >= 64 && h->ndecor >= 64 &&
           h->nat >= 8 && h->nwindow >= 32);
}

/* v1.6: WMG discovered by a heap scan is cached for this process
 * incarnation (pid+starttime). Some apps (QQ) expose no reachable
 * sDefault/class-object WMG, so without this every collect_roots()
 * in a batch (view_tree + extract_list) paid a full heap scan.
 * The cached candidate is re-evaluated (class/lists/score) on every
 * use; a stale/GC-moved address scores low and the heap fallback
 * runs exactly as before. */

/* Locate WMG candidates without scanning the heap: explicit ref,
 * calibrated sDefault slot, then every WMG-typed reference stored in
 * the WMG class object itself.  Returns count written to out[]. */
static int cheap_wmg_candidates(JVal *req, uint64_t *out, char (*vias)[48],
                                int max, int include_class_scan) {
  int n = 0;
  uint64_t v = 0;
  JVal *rv = JANY(req, "wmg_ref", "window_manager_global_ref");
  if (rv && rv->type == J_STR) {
    char err[128];
    if (parse_ref_str(rv->str, &v, err, sizeof(err)) && v && n < max) {
      rdiag_tried("explicit_wmg_ref");
      out[n] = v;
      snprintf(vias[n], 48, "explicit_ref");
      n++;
    }
  }
  if (g_cached_wmg && g_cached_wmg_pid == G.pid &&
      g_cached_wmg_starttime == G.starttime && n < max) {
    int dup = 0;
    for (int i = 0; i < n; i++) if (out[i] == g_cached_wmg) dup = 1;
    if (!dup) {
      rdiag_tried("cached_wmg_ref");
      out[n] = g_cached_wmg;
      snprintf(vias[n], 48, "cached_wmg_ref");
      n++;
    }
  }
  if (G.prof.wmg_class_addr && G.prof.wmg_sdefault_off >= 0) {
    rdiag_tried("profile_static_slot");
    if (rd_ref(G.prof.wmg_class_addr + (uint64_t)G.prof.wmg_sdefault_off,
               &v) && v) {
      int dup = 0;
      for (int i = 0; i < n; i++) if (out[i] == v) dup = 1;
      if (!dup && n < max) {
        out[n] = v;
        snprintf(vias[n], 48, "profile_static_slot");
        n++;
      }
    }
  }
  if (include_class_scan && G.prof.wmg_class_addr) {
    rdiag_tried("class_object_scan");
    unsigned char buf[1024];
    ssize_t got = read_mem(G.prof.wmg_class_addr, buf, sizeof(buf));
    if (got > 64) {
      for (ssize_t off = 8; off + 4 <= got && n < max; off += 4) {
        uint64_t cand = buf_ref(buf, (int)off);
        if (!cand || cand == G.prof.wmg_class_addr) continue;
        int dup = 0;
        for (int i = 0; i < n; i++) if (out[i] == cand) dup = 1;
        if (dup) continue;
        ClassInfo *ci = obj_class(cand);
        if (ci && is_wmg_class(ci)) {
          out[n] = cand;
          snprintf(vias[n], 48, "class_object_scan");
          n++;
        }
      }
    }
  }
  return n;
}

static int collect_roots(JVal *req, RootInfo **out_roots, char *how,
                         size_t howcap, uint64_t *wmg_out) {
  *out_roots = NULL;
  if (howcap) how[0] = 0;
  if (wmg_out) *wmg_out = 0;
  rdiag_reset();
  RootSet set;
  memset(&set, 0, sizeof(set));
  long want_display = jll(req, "display_id", -1);
  int fallback_allowed = jbool(req, "roots_fallback", 1);
  int force_fallback = jbool(req, "roots_deep_scan", 0) ||
                       jbool(req, "force_roots_fallback", 0);

  uint64_t cand_addr[16];
  char cand_via[16][48];
  WmgEval best;
  memset(&best, 0, sizeof(best));
  best.score = -100000;
  int have_best = 0;
  /* explicit ref + sDefault first; the class-object scan only runs
   * when those do not already yield a confident, consistent WMG, so
   * the normal path stays a handful of reads. */
  uint64_t seen_cand[32]; int nseen_cand = 0;
  for (int phase = 0; phase < 2; phase++) {
    if (phase == 1 &&
        have_best && best.score >= 60 && !best.inconsistent)
      break;
    int ncand = cheap_wmg_candidates(req, cand_addr, cand_via, 16,
                                     phase == 1);
    for (int i = 0; i < ncand; i++) {
      int seen = 0;
      for (int k = 0; k < nseen_cand; k++)
        if (seen_cand[k] == cand_addr[i]) seen = 1;
      if (seen) continue;
      if (nseen_cand < 32) seen_cand[nseen_cand++] = cand_addr[i];
      WmgEval e;
      eval_wmg(cand_addr[i], cand_via[i], &e);
      if (!have_best || e.score > best.score) {
        if (have_best) {
          rdiag_cand(best.addr, "wmg", best.via, best.score, 0,
                     "lower_score_than_chosen_wmg");
          wmg_eval_free(&best);
        }
        best = e;
        have_best = 1;
      } else {
        rdiag_cand(e.addr, "wmg", e.via, e.score, 0,
                   e.score < 20 ? e.reason
                                : "lower_score_than_chosen_wmg");
        wmg_eval_free(&e);
      }
    }
  }
  uint64_t wmg = 0;
  long expected = -1;
  if (have_best && best.score >= 20) {
    wmg = best.addr;
    snprintf(how, howcap, "%s", best.via);
    g_rdiag.wmg_score = best.score;
    g_rdiag.inconsistent = best.inconsistent;
    g_rdiag.roots_size = best.roots.valid ? best.roots.size : -1;
    g_rdiag.views_size = best.views.valid ? best.views.size : -1;
    g_rdiag.params_size = best.params.valid ? best.params.size : -1;
    g_rdiag.windowless_size =
        best.windowless.valid ? best.windowless.size : -1;
    snprintf(g_rdiag.roots_list_class,
             sizeof(g_rdiag.roots_list_class), "%s",
             best.roots.class_name);
    rdiag_cand(best.addr, "wmg", best.via, best.score, 1, best.reason);
    expected = process_wmg(&set, &best, fallback_allowed);
  } else if (have_best) {
    rdiag_cand(best.addr, "wmg", best.via, best.score, 0, best.reason);
    g_rdiag.wmg_score = best.score;
  }

  int display_matched = want_display < 0;
  for (int i = 0; i < set.n; i++)
    if (set.items[i].display_id == want_display) display_matched = 1;
  int need_heap = force_fallback || !wmg ||
                  (expected > 0 && set.n < expected) ||
                  (want_display >= 0 && expected > 0 && !display_matched);
  /* A consistent WMG whose lists are all empty is a genuinely
   * windowless process: do not pay for a heap scan on every call. */
  if (wmg && expected == 0 && set.n == 0 && !force_fallback)
    need_heap = 0;
  if (need_heap && fallback_allowed && !deadline_exceeded()) {
    g_rdiag.fallback_used = 1;
    g_rdiag.heap_scanned = 1;
    rdiag_tried("heap_scan");
    HeapCands h;
    memset(&h, 0, sizeof(h));
    long budget = clampl(jll(req, "roots_fallback_timeout_ms", 8000),
                         100, 30000);
    long long saved_deadline = G.deadline_ms;
    long long budget_deadline = now_ms() + budget;
    if (budget_deadline < G.deadline_ms) G.deadline_ms = budget_deadline;
    scan_objects(req, 0, heap_cand_cb, &h, &g_rdiag.scan);
    G.deadline_ms = saved_deadline;
    /* heap WMGs first: a consistent one outranks raw root candidates */
    for (int i = 0; i < h.nwmg; i++) {
      if (h.wmg[i] == wmg) continue;
      WmgEval e;
      eval_wmg(h.wmg[i], "heap_scan", &e);
      if (e.score >= 20) {
        rdiag_cand(e.addr, "wmg", "heap_scan", e.score, 1, e.reason);
        long exp2 = process_wmg(&set, &e, 1);
        if (exp2 > expected) expected = exp2;
        if (!wmg || e.score > g_rdiag.wmg_score) {
          wmg = e.addr;
          snprintf(how, howcap, "heap_scan");
          g_rdiag.wmg_score = e.score;
          if (g_rdiag.roots_size < 0) {
            g_rdiag.roots_size = e.roots.valid ? e.roots.size : -1;
            g_rdiag.views_size = e.views.valid ? e.views.size : -1;
            g_rdiag.params_size = e.params.valid ? e.params.size : -1;
            snprintf(g_rdiag.roots_list_class,
                     sizeof(g_rdiag.roots_list_class), "%s",
                     e.roots.class_name);
          }
        }
      } else {
        rdiag_cand(e.addr, "wmg", "heap_scan", e.score, 0, e.reason);
      }
      wmg_eval_free(&e);
    }
    for (int i = 0; i < h.nat; i++)
      process_activity_thread(&set, h.at[i]);
    if (h.nwindow) rdiag_tried("heap_window_scan");
    for (int i = 0; i < h.nwindow; i++)
      process_window(&set, h.window[i], "heap_window_scan", 30);
    if (h.ndecor) rdiag_tried("heap_decor_view_scan");
    for (int i = 0; i < h.ndecor; i++)
      root_from_view(&set, h.decor[i], "heap_decor_view_scan", 30, 0,
                     "decor_view");
    if (h.nvri) rdiag_tried("heap_view_root_scan");
    for (int i = 0; i < h.nvri; i++)
      rootset_add(&set, h.vri[i], "heap_view_root_scan", 0, 0, 0);
  }
  if (have_best) wmg_eval_free(&best);
  if (wmg) {
    g_cached_wmg = wmg;
    g_cached_wmg_pid = G.pid;
    g_cached_wmg_starttime = G.starttime;
  }
  if (wmg_out) *wmg_out = wmg;
  if (!wmg && set.n == 0) {
    free(set.items);
    return -1;
  }
  if (!how[0]) snprintf(how, howcap, "%s", wmg ? "unknown" : "not_found");
  /* display filter last, so discovery/scoring saw every window.
   * Unknown-display roots are kept unless include_unknown_display=0,
   * matching the previous behaviour for ROMs without mDisplayId. */
  int keep_unknown = jbool(req, "include_unknown_display", 1);
  int kept = 0;
  for (int i = 0; i < set.n; i++) {
    RootInfo *ri = &set.items[i];
    if (want_display >= 0 && ri->display_id >= 0 &&
        ri->display_id != want_display)
      continue;
    if (want_display >= 0 && ri->display_id < 0 && !keep_unknown)
      continue;
    set.items[kept++] = *ri;
  }
  set.n = kept;
  if (set.n == 0) snprintf(g_rdiag.source, sizeof(g_rdiag.source), "none");
  else {
    int mixed = 0;
    for (int i = 1; i < set.n; i++)
      if (strcmp(set.items[i].found_via, set.items[0].found_via) != 0)
        mixed = 1;
    snprintf(g_rdiag.source, sizeof(g_rdiag.source), "%s",
             mixed ? "mixed" : set.items[0].found_via);
  }
  *out_roots = set.items;
  return set.n;
}
static void emit_root(StrBuf *b, RootInfo *ri, int index) {
  sb_addf(b, "{\"index\":%d,\"root_ref\":", index);
  emit_ref(b, ri->root_addr);
  sb_add(b, ",\"view_ref\":");
  if (ri->view_addr) emit_ref(b, ri->view_addr); else sb_add(b, "null");
  sb_add(b, ",\"attrs_ref\":");
  if (ri->attrs_addr) emit_ref(b, ri->attrs_addr); else sb_add(b, "null");
  sb_addf(b, ",\"display_id\":%d,\"type\":%d,\"flags\":%d,\"format\":%d,"
             "\"width\":%d,\"height\":%d,\"root_width\":%d,\"root_height\":%d,"
             "\"secure\":%s,\"score\":%d,\"found_via\":",
          ri->display_id, ri->type, ri->flags, ri->format, ri->width,
          ri->height, ri->root_width, ri->root_height,
          (ri->flags & 0x2000) ? "true" : "false", ri->score);
  sb_json_str(b, ri->found_via);
  sb_add(b, ",\"title\":");
  sb_json_str(b, ri->title);
  sb_add(b, "}");
}
static void emit_wmg_ref(StrBuf *b, uint64_t wmg) {
  sb_add(b, ",\"wmg_ref\":");
  if (wmg) emit_ref(b, wmg); else sb_add(b, "null");
}
static void emit_roots_error(StrBuf *out, const char *mode) {
  sb_add(out, "{\"ok\":false,\"mode\":");
  sb_json_str(out, mode);
  sb_addf(out, ",\"pid\":%d,\"starttime\":%lld,\"error\":{\"code\":"
               "\"wmg_not_found\",\"message\":"
               "\"no WindowManagerGlobal or ViewRootImpl candidate "
               "validated (profile stale or process has no windows); "
               "see roots_diag, run calibrate\"}",
          G.pid, G.starttime);
  emit_roots_diag(out);
  sb_addf(out, ",\"elapsed_ms\":%lld}",
          (long long)(now_ms() - G.req_start_ms));
}
static void mode_roots(JVal *req, StrBuf *out) {
  char how[64] = "";
  uint64_t wmg = 0;
  RootInfo *roots = NULL;
  int n = collect_roots(req, &roots, how, sizeof(how), &wmg);
  if (n < 0) {
    emit_roots_error(out, "roots");
    return;
  }
  begin_ok(out, "roots");
  emit_wmg_ref(out, wmg);
  sb_add(out, ",\"wmg_found_via\":"); sb_json_str(out, how);
  sb_add(out, ",\"roots_source\":"); sb_json_str(out, g_rdiag.source);
  sb_addf(out, ",\"count\":%d,\"roots\":[", n);
  for (int i = 0; i < n; i++) {
    if (i) sb_add(out, ",");
    emit_root(out, &roots[i], i);
  }
  sb_add(out, "]");
  emit_roots_diag(out);
  end_ok(out);
  free(roots);
}
/* View flags (android.view.View): visibility in bits 0x0c, disabled
 * 0x20, clickable 0x4000, long-clickable 0x200000. */
#define VIEW_VIS_MASK 0x0000000c
#define VIEW_GONE 0x00000008
#define VIEW_INVISIBLE 0x00000004
#define VIEW_DISABLED 0x00000020
#define VIEW_CLICKABLE 0x00004000
#define VIEW_LONG_CLICKABLE 0x00200000
#define VIEW_FOCUSABLE_MASK 0x00000011
typedef struct {
  const char *query;
  int include_gone;
  int max_nodes, max_depth, count, truncated;
  StrBuf *nodes;
  int first;
} ViewCtx;
static int view_is_password(uint64_t addr, ClassInfo *ci) {
  if (contains_ci(ci->name, "password")) return 1;
  int32_t input_type = 0;
  if (get_int_field(addr, ci, "mInputType", &input_type)) {
    int variation = input_type & 0x00000ff0;
    if (variation == 0x80 || variation == 0xe0 || variation == 0x90) return 1;
  }
  uint64_t tm = 0;
  if (get_ref_field(addr, ci, "mTransformationMethod", &tm) && tm) {
    ClassInfo *tc = obj_class(tm);
    if (tc && contains_ci(tc->name, "PasswordTransformationMethod")) return 1;
  }
  return 0;
}
/* View transform from mTransformationInfo (translation/scale/pivot/
 * alpha). Defaults are identity; fields are resolved by name so
 * obfuscated app classes still work via the framework superclass. */
typedef struct {
  float tx, ty, sx, sy, px, py, alpha;
  int has;
} ViewTransform;
static void view_transform(uint64_t addr, ClassInfo *ci, ViewTransform *tr) {
  tr->tx = tr->ty = tr->px = tr->py = 0;
  tr->sx = tr->sy = tr->alpha = 1;
  tr->has = 0;
  uint64_t ti = 0;
  if (!get_ref_field(addr, ci, "mTransformationInfo", &ti) || !ti) return;
  ClassInfo *tc = obj_class(ti);
  if (!tc) return;
  float v;
  if (get_float_field(ti, tc, "mTranslationX", &v)) { tr->tx = v; tr->has = 1; }
  if (get_float_field(ti, tc, "mTranslationY", &v)) { tr->ty = v; tr->has = 1; }
  if (get_float_field(ti, tc, "mScaleX", &v) && v > 0.01f && v < 100) { tr->sx = v; tr->has = 1; }
  if (get_float_field(ti, tc, "mScaleY", &v) && v > 0.01f && v < 100) { tr->sy = v; tr->has = 1; }
  if (get_float_field(ti, tc, "mPivotX", &v)) tr->px = v;
  if (get_float_field(ti, tc, "mPivotY", &v)) tr->py = v;
  if (get_float_field(ti, tc, "mAlpha", &v)) { tr->alpha = v; tr->has = 1; }
}
static void view_walk(ViewCtx *vc, uint64_t addr, uint64_t parent,
                      int depth, const char *path, int abs_x, int abs_y,
                      int root_index, uint64_t *seen, int *nseen,
                      double acc_sx, double acc_sy, int ancestor_visible) {
  if (!addr || vc->count >= vc->max_nodes || depth > vc->max_depth) {
    if (addr && vc->count >= vc->max_nodes) vc->truncated = 1;
    return;
  }
  if (deadline_exceeded() || sb_over(vc->nodes)) { vc->truncated = 1; return; }
  for (int i = 0; i < *nseen; i++) if (seen[i] == addr) return; /* cycle */
  if (*nseen < 200000) seen[(*nseen)++] = addr;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return;
  int32_t left = 0, top = 0, right = 0, bottom = 0, scroll_x = 0, scroll_y = 0;
  int32_t view_flags = 0, id = -1;
  get_int_field(addr, ci, "mLeft", &left);
  get_int_field(addr, ci, "mTop", &top);
  get_int_field(addr, ci, "mRight", &right);
  get_int_field(addr, ci, "mBottom", &bottom);
  get_int_field(addr, ci, "mScrollX", &scroll_x);
  get_int_field(addr, ci, "mScrollY", &scroll_y);
  get_int_field(addr, ci, "mViewFlags", &view_flags);
  get_int_field(addr, ci, "mID", &id);
  int vis = view_flags & VIEW_VIS_MASK;
  int gone = vis == VIEW_GONE;
  if (gone && !vc->include_gone) return;
  ViewTransform tr;
  view_transform(addr, ci, &tr);
  /* Effective (screen) bounds: layout position + translation,
   * scaled around the pivot, under accumulated ancestor scale.
   * a11y bounds are screen bounds, so matching needs these, not
   * raw mLeft/mTop (pager/animated views were systematically off). */
  double eff_sx = acc_sx * tr.sx, eff_sy = acc_sy * tr.sy;
  int my_abs_x = abs_x + (int)lround((left + tr.tx) * acc_sx +
                                     tr.px * acc_sx * (1 - tr.sx));
  int my_abs_y = abs_y + (int)lround((top + tr.ty) * acc_sy +
                                     tr.py * acc_sy * (1 - tr.sy));
  int eff_w = (int)lround((right - left) * eff_sx);
  int eff_h = (int)lround((bottom - top) * eff_sy);
  int visible_effective = ancestor_visible && vis == 0 && tr.alpha > 0.01f;
  /* text / description */
  char *text = NULL, *desc = NULL, *hint = NULL;
  int password = view_is_password(addr, ci);
  uint64_t tref = 0;
  if (get_ref_field(addr, ci, "mText", &tref) && tref) {
    ClassInfo *tc = obj_class(tref);
    if (tc) text = charseq_text(tref, tc, 4096, NULL);
  }
  if (get_ref_field(addr, ci, "mContentDescription", &tref) && tref) {
    ClassInfo *tc = obj_class(tref);
    if (tc) desc = charseq_text(tref, tc, 4096, NULL);
  }
  if (get_ref_field(addr, ci, "mHint", &tref) && tref) {
    ClassInfo *tc = obj_class(tref);
    if (tc) hint = charseq_text(tref, tc, 1024, NULL);
  }
  int matches = 1;
  if (vc->query && *vc->query) {
    matches = (text && contains_ci(text, vc->query)) ||
              (desc && contains_ci(desc, vc->query)) ||
              contains_ci(ci->name, vc->query) ||
              (hint && contains_ci(hint, vc->query));
    if (!matches) {
      char idbuf[32];
      snprintf(idbuf, sizeof(idbuf), "%d", id);
      matches = strcmp(idbuf, vc->query) == 0;
    }
  }
  /* children first (needed for child_refs + list_info), emit after */
  uint64_t children[1024];
  int nchildren = 0;
  uint64_t child_arr = 0;
  int32_t child_count = -1;
  if (get_ref_field(addr, ci, "mChildren", &child_arr) && child_arr) {
    get_int_field(addr, ci, "mChildrenCount", &child_count);
    int32_t alen = 0;
    array_length(child_arr, &alen);
    if (child_count < 0 || child_count > alen) child_count = alen;
    for (int32_t i = 0; i < child_count && nchildren < 1024; i++) {
      uint64_t c = 0;
      array_ref_at(child_arr, i, &c);
      if (c) children[nchildren++] = c;
    }
  }
  if (matches) {
    StrBuf *b = vc->nodes;
    if (!vc->first) sb_add(b, ",");
    vc->first = 0;
    vc->count++;
    sb_add(b, "{\"ref\":"); emit_ref(b, addr);
    sb_add(b, ",\"addr\":"); sb_addr(b, addr);
    sb_add(b, ",\"class\":"); sb_json_str(b, ci->name);
    sb_addf(b, ",\"root_index\":%d,\"depth\":%d,\"path\":", root_index, depth);
    sb_json_str(b, path);
    sb_add(b, ",\"parent_ref\":");
    if (parent) emit_ref(b, parent); else sb_add(b, "null");
    sb_addf(b, ",\"bounds\":{\"left\":%d,\"top\":%d,\"right\":%d,\"bottom\":%d,"
               "\"abs_left\":%d,\"abs_top\":%d,\"abs_right\":%d,\"abs_bottom\":%d,"
               "\"width\":%d,\"height\":%d}",
            left, top, right, bottom, my_abs_x, my_abs_y,
            my_abs_x + eff_w, my_abs_y + eff_h, eff_w, eff_h);
    if (tr.has && (tr.tx != 0 || tr.ty != 0 || tr.sx != 1 || tr.sy != 1 ||
                   tr.alpha != 1)) {
      sb_addf(b, ",\"transform\":{\"translation_x\":%.2f,"
                 "\"translation_y\":%.2f,\"scale_x\":%.4f,\"scale_y\":%.4f,"
                 "\"pivot_x\":%.1f,\"pivot_y\":%.1f,\"alpha\":%.3f}",
              tr.tx, tr.ty, tr.sx, tr.sy, tr.px, tr.py, tr.alpha);
    }
    sb_addf(b, ",\"id\":%d,\"id_hex\":\"0x%08x\"", id, (uint32_t)id);
    sb_add(b, ",\"text\":");
    if (password && text && *text) sb_add(b, "\"***\"");
    else if (text) sb_json_str(b, text);
    else sb_add(b, "null");
    sb_add(b, ",\"content_description\":");
    if (desc) sb_json_str(b, desc); else sb_add(b, "null");
    sb_add(b, ",\"hint\":");
    if (hint) sb_json_str(b, hint); else sb_add(b, "null");
    int clickable = (view_flags & VIEW_CLICKABLE) != 0;
    if (!clickable) {
      uint64_t li = 0;
      if (get_ref_field(addr, ci, "mListenerInfo", &li) && li) {
        ClassInfo *lc = obj_class(li);
        uint64_t listener = 0;
        if (lc && get_ref_field(li, lc, "mOnClickListener", &listener) && listener)
          clickable = 1;
      }
    }
    sb_addf(b, ",\"clickable\":%s,\"long_clickable\":%s,\"enabled\":%s,"
               "\"visible\":%s,\"gone\":%s,\"password\":%s,\"focusable\":%s",
            clickable ? "true" : "false",
            (view_flags & VIEW_LONG_CLICKABLE) ? "true" : "false",
            (view_flags & VIEW_DISABLED) ? "false" : "true",
            vis == 0 ? "true" : "false", gone ? "true" : "false",
            password ? "true" : "false",
            (view_flags & VIEW_FOCUSABLE_MASK) ? "true" : "false");
    sb_addf(b, ",\"visible_effective\":%s",
            visible_effective ? "true" : "false");
    if (scroll_x || scroll_y)
      sb_addf(b, ",\"scroll_x\":%d,\"scroll_y\":%d", scroll_x, scroll_y);
    /* list / adapter info */
    uint64_t adapter = 0;
    if (get_ref_field(addr, ci, "mAdapter", &adapter) && adapter) {
      ClassInfo *ac = obj_class(adapter);
      int32_t item_count = -1;
      get_int_field(addr, ci, "mItemCount", &item_count);
      sb_add(b, ",\"list_info\":{\"adapter_ref\":");
      emit_ref(b, adapter);
      sb_add(b, ",\"adapter_class\":");
      if (ac) sb_json_str(b, ac->name); else sb_add(b, "null");
      sb_addf(b, ",\"item_count\":%d,\"child_count\":%d}", item_count, nchildren);
    } else if (nchildren > 0 || class_is_subclass_of(ci, "android.view.ViewGroup")) {
      sb_addf(b, ",\"list_info\":{\"child_count\":%d}", nchildren);
    }
    sb_add(b, ",\"child_refs\":[");
    int emit_children = nchildren > 256 ? 256 : nchildren;
    for (int i = 0; i < emit_children; i++) {
      if (i) sb_add(b, ",");
      emit_ref(b, children[i]);
    }
    sb_addf(b, "],\"child_count\":%d}", nchildren);
  }
  free(text); free(desc); free(hint);
  for (int i = 0; i < nchildren; i++) {
    char child_path[512];
    snprintf(child_path, sizeof(child_path), "%s/%d", path, i);
    view_walk(vc, children[i], addr, depth + 1, child_path,
              my_abs_x - (int)lround(scroll_x * eff_sx),
              my_abs_y - (int)lround(scroll_y * eff_sy), root_index,
              seen, nseen, eff_sx, eff_sy, visible_effective);
    if (vc->count >= vc->max_nodes) { vc->truncated = 1; break; }
  }
}
static void mode_view_tree(JVal *req, StrBuf *out) {
  char how[64] = "";
  uint64_t wmg = 0;
  RootInfo *roots = NULL;
  int nroots = collect_roots(req, &roots, how, sizeof(how), &wmg);
  if (nroots < 0) {
    emit_roots_error(out, "view_tree");
    return;
  }
  long only_root = jll(req, "root_index", -1);
  ViewCtx vc;
  memset(&vc, 0, sizeof(vc));
  vc.query = jstr(req, "query");
  vc.include_gone = jbool(req, "include_gone", 0);
  vc.max_nodes = clampi((int)jll(req, "max_nodes", 2000), 1, 20000);
  vc.max_depth = clampi((int)jll(req, "max_depth", 64), 1, 256);
  vc.first = 1;
  StrBuf nodes;
  sb_init(&nodes, G.max_output);
  vc.nodes = &nodes;
  uint64_t *seen = (uint64_t *)calloc(200000, sizeof(uint64_t));
  int nseen = 0;
  for (int i = 0; i < nroots; i++) {
    if (only_root >= 0 && i != only_root) continue;
    if (!roots[i].view_addr) continue;
    char path[64];
    snprintf(path, sizeof(path), "%d", i);
    view_walk(&vc, roots[i].view_addr, 0, 0, path, 0, 0, i, seen, &nseen,
              1, 1, 1);
  }
  free(seen);
  begin_ok(out, "view_tree");
  emit_wmg_ref(out, wmg);
  sb_add(out, ",\"wmg_found_via\":"); sb_json_str(out, how);
  sb_add(out, ",\"roots_source\":"); sb_json_str(out, g_rdiag.source);
  sb_addf(out, ",\"root_count\":%d,\"roots\":[", nroots);
  for (int i = 0; i < nroots; i++) {
    if (i) sb_add(out, ",");
    emit_root(out, &roots[i], i);
  }
  sb_addf(out, "],\"node_count\":%d,\"truncated\":%s,\"nodes\":[",
          vc.count, (vc.truncated || nodes.truncated) ? "true" : "false");
  if (nodes.s) sb_add(out, nodes.s);
  sb_add(out, "]");
  emit_roots_diag(out);
  end_ok(out);
  sb_free(&nodes);
  free(roots);
}

/* ------------------------------------------------------------------ */
/* extract_list: View / Adapter / collection -> structured items       */
/* ------------------------------------------------------------------ */
typedef struct {
  uint64_t addr;
  char class_name[256];
  char path[512];
  long size;
  int score;
  char reasons[1024];
} Candidate;
typedef struct {
  Candidate *items;
  int n, cap;
  long adapter_count; /* -1 unknown */
} CandList;
static void cand_add(CandList *cl, uint64_t addr, ClassInfo *ci,
                     const char *path, long size, int score,
                     const char *reasons) {
  for (int i = 0; i < cl->n; i++)
    if (cl->items[i].addr == addr) {
      if (score > cl->items[i].score) {
        cl->items[i].score = score;
        snprintf(cl->items[i].path, sizeof(cl->items[i].path), "%s", path);
        snprintf(cl->items[i].reasons, sizeof(cl->items[i].reasons), "%s", reasons);
      }
      return;
    }
  if (cl->n >= cl->cap) {
    int nc = cl->cap ? cl->cap * 2 : 32;
    Candidate *ni = (Candidate *)realloc(cl->items, sizeof(Candidate) * (size_t)nc);
    if (!ni) return;
    cl->items = ni; cl->cap = nc;
  }
  Candidate *c = &cl->items[cl->n++];
  c->addr = addr;
  snprintf(c->class_name, sizeof(c->class_name), "%s", ci ? ci->name : "");
  snprintf(c->path, sizeof(c->path), "%s", path);
  c->size = size; c->score = score;
  snprintf(c->reasons, sizeof(c->reasons), "%s", reasons);
}
static void reason_add(char *buf, size_t cap, const char *r, int delta,
                       int *score) {
  *score += delta;
  size_t L = strlen(buf);
  if (L && L + 1 < cap) { buf[L++] = ';'; buf[L] = 0; }
  snprintf(buf + L, cap - L, "%s(%+d)", r, delta);
}
/* Score a collection/array as "the adapter's data list". */
static void score_candidate(CandList *cl, uint64_t addr, ClassInfo *ci,
                            const char *path, const char *field_name,
                            int depth) {
  int kind = coll_kind(ci);
  if (kind == COL_NONE) return;
  long size = coll_size(addr, ci, kind);
  int score = 0;
  char reasons[1024] = "";
  if (size > 0) reason_add(reasons, sizeof(reasons), "non_empty", 20, &score);
  if (size >= 50) reason_add(reasons, sizeof(reasons), "large_data_list", 15, &score);
  else if (size >= 10) reason_add(reasons, sizeof(reasons), "medium_data_list", 10, &score);
  else if (size == 0) reason_add(reasons, sizeof(reasons), "empty", -30, &score);
  else reason_add(reasons, sizeof(reasons), "size_unknown", -5, &score);
  if (cl->adapter_count > 0 && size == cl->adapter_count)
    reason_add(reasons, sizeof(reasons), "size_matches_adapter_count", 40, &score);
  else if (cl->adapter_count > 0 && size > cl->adapter_count)
    reason_add(reasons, sizeof(reasons), "size_exceeds_adapter_count", -10, &score);
  static const char *const good_fields[] = {
    "data", "list", "items", "mdata", "mlist", "mitems", "differ",
    "currentlist", "mcurrentlist", "snapshot", "readonlylist",
    "mreadonlylist", "source", "records", "rows", "entries", NULL
  };
  char lower[128];
  snprintf(lower, sizeof(lower), "%s", field_name ? field_name : "");
  for (size_t i = 0; lower[i]; i++) lower[i] = (char)tolower((unsigned char)lower[i]);
  for (int i = 0; good_fields[i]; i++)
    if (strcmp(lower, good_fields[i]) == 0) {
      reason_add(reasons, sizeof(reasons), "data_field_name", 25, &score);
      break;
    }
  /* substring field names: mFeedDataList, awemeList, mItemsCache... */
  if (!strstr(reasons, "data_field_name") &&
      (strstr(lower, "data") || strstr(lower, "list") ||
       strstr(lower, "items") || strstr(lower, "feed") ||
       strstr(lower, "aweme") || strstr(lower, "records")))
    reason_add(reasons, sizeof(reasons), "data_field_substring", 12, &score);
  if (strstr(lower, "cache") || strstr(lower, "pool") ||
      strstr(lower, "recycl") || strstr(lower, "observer") ||
      strstr(lower, "listener"))
    reason_add(reasons, sizeof(reasons), "cache_or_pool_field", -20, &score);
  if (cl->adapter_count > 0 && size > 0 && size < cl->adapter_count &&
      size * 2 >= cl->adapter_count)
    reason_add(reasons, sizeof(reasons), "size_near_adapter_count", 15, &score);
  if (cl->adapter_count > 0 && size == 0)
    reason_add(reasons, sizeof(reasons), "empty_but_adapter_has_items",
               -25, &score);
  if (contains_ci(path, "differ") || contains_ci(path, "AsyncListDiffer"))
    reason_add(reasons, sizeof(reasons), "async_list_differ", 30, &score);
  if (contains_ci(ci->name, "PagedList") || contains_ci(path, "paged"))
    reason_add(reasons, sizeof(reasons), "paged_list", 15, &score);
  if (kind == COL_MAP_HASH || kind == COL_TREEMAP || kind == COL_SPARSE)
    reason_add(reasons, sizeof(reasons), "map_not_list", -15, &score);
  if (kind == COL_ARRAY && ci->desc[1] && ci->desc[1] != 'L' && ci->desc[1] != '[')
    reason_add(reasons, sizeof(reasons), "primitive_array", -40, &score);
  if (depth == 0) reason_add(reasons, sizeof(reasons), "direct_field", 10, &score);
  else if (depth >= 3) reason_add(reasons, sizeof(reasons), "deep_in_graph", -10, &score);
  /* element type sanity */
  if (size > 0) {
    uint64_t *elems = NULL; long total = -1;
    int ne = coll_elements(addr, ci, kind, 0, 8, &elems, &total);
    int view_like = 0, string_like = 0, object_like = 0, null_like = 0;
    for (int i = 0; i < ne; i++) {
      if (!elems[i]) { null_like++; continue; }
      ClassInfo *ec = obj_class(elems[i]);
      if (!ec) continue;
      if (class_is_subclass_of(ec, "android.view.View")) view_like++;
      else if (is_string_class(ec)) string_like++;
      else object_like++;
    }
    free(elems);
    if (view_like) reason_add(reasons, sizeof(reasons), "elements_are_views", -35, &score);
    if (object_like) reason_add(reasons, sizeof(reasons), "object_elements", 15, &score);
    if (string_like) reason_add(reasons, sizeof(reasons), "string_elements", 10, &score);
    if (ne > 0 && null_like * 2 > ne)
      reason_add(reasons, sizeof(reasons), "mostly_null_elements", -20, &score);
    else if (ne >= 4 && null_like == 0)
      reason_add(reasons, sizeof(reasons), "dense_elements", 8, &score);
  }
  cand_add(cl, addr, ci, path, size, score, reasons);
}
/* BFS over the adapter's reference-field graph looking for data lists.
 * Contexts, views, resources and listeners are not traversed. */
static int graph_skip_class(ClassInfo *ci) {
  const char *n = ci->name;
  return class_is_subclass_of(ci, "android.view.View") ||
         class_is_subclass_of(ci, "android.content.Context") ||
         contains_ci(n, "Resources") || contains_ci(n, "Listener") ||
         contains_ci(n, "Observer") || contains_ci(n, "Handler") ||
         contains_ci(n, "Looper") || contains_ci(n, "Executor") ||
         is_string_class(ci) || class_is_subclass_of(ci, "java.lang.Number");
}
typedef struct { uint64_t addr; int depth; char path[512]; } GraphNode;
static void adapter_graph_search(CandList *cl, uint64_t adapter) {
  /* heap queue: 1024 nodes x 512B path would overflow small stacks */
  GraphNode *queue = (GraphNode *)calloc(1024, sizeof(GraphNode));
  uint64_t *seen = (uint64_t *)calloc(1024, sizeof(uint64_t));
  if (!queue || !seen) { free(queue); free(seen); return; }
  int qh = 0, qt = 0;
  int nseen = 0;
  queue[qt].addr = adapter; queue[qt].depth = 0;
  snprintf(queue[qt].path, sizeof(queue[qt].path), "adapter");
  qt++;
  seen[nseen++] = adapter;
  while (qh < qt && !deadline_exceeded()) {
    GraphNode node = queue[qh++];
    ClassInfo *ci = obj_class(node.addr);
    if (!ci) continue;
    /* AsyncListDiffer fast path: its read-only current list is the data */
    if (contains_ci(ci->name, "AsyncListDiffer")) {
      const char *names[] = {"mReadOnlyList", "mList", NULL};
      for (int i = 0; names[i]; i++) {
        uint64_t lst = 0;
        if (get_ref_field(node.addr, ci, names[i], &lst) && lst) {
          ClassInfo *lc = obj_class(lst);
          if (lc) {
            char p[512];
            snprintf(p, sizeof(p), "%s.%s", node.path, names[i]);
            score_candidate(cl, lst, lc, p, names[i], node.depth);
            /* boost: this is the differ's authoritative list */
            for (int j = 0; j < cl->n; j++)
              if (cl->items[j].addr == lst) cl->items[j].score += 20;
          }
        }
      }
    }
    if (node.depth >= 4) continue;
    ClassInfo *chain[64];
    int nchain = hierarchy(ci, chain, 64);
    for (int i = 0; i < nchain; i++) {
      load_fields(chain[i]);
      for (int j = 0; j < chain[i]->nfields; j++) {
        FieldInfo *f = &chain[i]->fields[j];
        if (f->is_static || !type_is_ref(f->type)) continue;
        if (strncmp(f->name, "shadow$_", 8) == 0) continue;
        if (is_sensitive_name(f->name)) continue;
        uint64_t v = 0;
        if (!rd_ref(node.addr + f->offset, &v) || !v) continue;
        ClassInfo *vc = obj_class(v);
        if (!vc) continue;
        char p[512];
        snprintf(p, sizeof(p), "%s.%s", node.path, f->name);
        if (coll_kind(vc) != COL_NONE)
          score_candidate(cl, v, vc, p, f->name, node.depth);
        int already = 0;
        for (int s = 0; s < nseen; s++) if (seen[s] == v) already = 1;
        if (already || qt >= 1024 || nseen >= 1024) continue;
        if (graph_skip_class(vc)) continue;
        if (coll_kind(vc) != COL_NONE && !contains_ci(vc->name, "Differ") &&
            !contains_ci(f->name, "differ"))
          continue; /* do not descend into data elements */
        seen[nseen++] = v;
        queue[qt].addr = v;
        queue[qt].depth = node.depth + 1;
        snprintf(queue[qt].path, sizeof(queue[qt].path), "%s", p);
        qt++;
      }
    }
  }
  free(queue);
  free(seen);
}
static int cand_cmp(const void *a, const void *b) {
  const Candidate *ca = (const Candidate *)a, *cb = (const Candidate *)b;
  if (cb->score != ca->score) return cb->score - ca->score;
  if (cb->size != ca->size) return cb->size > ca->size ? 1 : -1;
  return 0;
}
static long adapter_item_count(uint64_t adapter, ClassInfo *ac,
                               uint64_t view, ClassInfo *vc) {
  int32_t v;
  if (view && vc && get_int_field(view, vc, "mItemCount", &v) && v >= 0) return v;
  const char *names[] = {"mItemCount", "itemCount", "mCount", "count",
                         "getItemCount", NULL};
  for (int i = 0; names[i]; i++)
    if (get_int_field(adapter, ac, names[i], &v) && v >= 0) return v;
  return -1;
}
/* Degraded path: texts of currently-bound child views. */
static void bound_views_items(StrBuf *b, uint64_t view, int *count,
                              long offset, long limit, int depth,
                              uint64_t *seen, int *nseen) {
  if (!view || depth > 8 || *count >= offset + limit) return;
  for (int i = 0; i < *nseen; i++) if (seen[i] == view) return;
  if (*nseen < 4096) seen[(*nseen)++] = view;
  ClassInfo *ci = obj_class(view);
  if (!ci) return;
  uint64_t tref = 0;
  char *text = NULL, *desc = NULL;
  if (get_ref_field(view, ci, "mText", &tref) && tref) {
    ClassInfo *tc = obj_class(tref);
    if (tc) text = charseq_text(tref, tc, 2048, NULL);
  }
  if (get_ref_field(view, ci, "mContentDescription", &tref) && tref) {
    ClassInfo *tc = obj_class(tref);
    if (tc) desc = charseq_text(tref, tc, 2048, NULL);
  }
  if ((text && *text) || (desc && *desc)) {
    if (*count >= offset) {
      if (*count > offset) sb_add(b, ",");
      sb_add(b, "{\"ref\":"); emit_ref(b, view);
      sb_add(b, ",\"class\":"); sb_json_str(b, ci->name);
      sb_add(b, ",\"text\":");
      if (view_is_password(view, ci)) sb_add(b, "\"***\"");
      else if (text) sb_json_str(b, text);
      else sb_add(b, "null");
      sb_add(b, ",\"content_description\":");
      if (desc) sb_json_str(b, desc); else sb_add(b, "null");
      sb_add(b, ",\"source\":\"bound_view\"}");
    }
    (*count)++;
  }
  free(text); free(desc);
  uint64_t child_arr = 0;
  int32_t child_count = -1;
  if (get_ref_field(view, ci, "mChildren", &child_arr) && child_arr) {
    get_int_field(view, ci, "mChildrenCount", &child_count);
    int32_t alen = 0;
    array_length(child_arr, &alen);
    if (child_count < 0 || child_count > alen) child_count = alen;
    for (int32_t i = 0; i < child_count; i++) {
      uint64_t c = 0;
      array_ref_at(child_arr, i, &c);
      if (c) bound_views_items(b, c, count, offset, limit, depth + 1, seen, nseen);
    }
  }
}

/* No-target extract_list: enumerate EVERY adapter view in the
 * window roots, score each (visible/on-screen/container/item-count/
 * data-list plausibility), and let the caller pick by adapter_index
 * instead of silently returning whichever list was largest. */
typedef struct {
  uint64_t view, adapter;
  char view_class[256], adapter_class[256];
  long item_count;      /* -1 unknown */
  long data_size;       /* best data-list candidate size, -1 none */
  int data_score;
  int children, depth, visible_effective, gone;
  int abs_left, abs_top, abs_right, abs_bottom;
  int score;
  char reasons[512];
} AdapterEntry;
typedef struct {
  AdapterEntry entries[128];
  int nentries;
  int searched_views;
  uint64_t seen[8192];
  int nseen;
} AdapterSearch;
static void adapter_reason(AdapterEntry *e, const char *r, int delta) {
  e->score += delta;
  size_t L = strlen(e->reasons);
  if (L && L + 1 < sizeof(e->reasons)) { e->reasons[L++] = ';'; e->reasons[L] = 0; }
  snprintf(e->reasons + L, sizeof(e->reasons) - L, "%s(%+d)", r, delta);
}
static void adapter_search_walk(AdapterSearch *as, uint64_t addr, int depth,
                                int abs_x, int abs_y, int ancestor_visible) {
  if (!addr || depth > 64) return;
  for (int i = 0; i < as->nseen; i++) if (as->seen[i] == addr) return;
  if (as->nseen < 8192) as->seen[as->nseen++] = addr;
  as->searched_views++;
  ClassInfo *ci = obj_class(addr);
  if (!ci) return;
  int32_t left = 0, top = 0, right = 0, bottom = 0, view_flags = 0;
  int32_t scroll_x = 0, scroll_y = 0;
  get_int_field(addr, ci, "mLeft", &left);
  get_int_field(addr, ci, "mTop", &top);
  get_int_field(addr, ci, "mRight", &right);
  get_int_field(addr, ci, "mBottom", &bottom);
  get_int_field(addr, ci, "mViewFlags", &view_flags);
  get_int_field(addr, ci, "mScrollX", &scroll_x);
  get_int_field(addr, ci, "mScrollY", &scroll_y);
  ViewTransform tr;
  view_transform(addr, ci, &tr);
  int my_x = abs_x + left + (int)lround(tr.tx);
  int my_y = abs_y + top + (int)lround(tr.ty);
  int vis = view_flags & VIEW_VIS_MASK;
  int visible_effective = ancestor_visible && vis == 0 && tr.alpha > 0.01f;
  uint64_t adapter = 0;
  if (get_ref_field(addr, ci, "mAdapter", &adapter) && adapter &&
      as->nentries < 128) {
    ClassInfo *ac = obj_class(adapter);
    AdapterEntry *e = &as->entries[as->nentries++];
    memset(e, 0, sizeof(*e));
    e->view = addr;
    e->adapter = adapter;
    snprintf(e->view_class, sizeof(e->view_class), "%s", ci->name);
    snprintf(e->adapter_class, sizeof(e->adapter_class), "%s",
             ac ? ac->name : "");
    e->item_count = ac ? adapter_item_count(adapter, ac, addr, ci) : -1;
    e->data_size = -1;
    e->data_score = -100000;
    int32_t cc = 0; get_int_field(addr, ci, "mChildrenCount", &cc);
    e->children = cc;
    e->depth = depth;
    e->visible_effective = visible_effective;
    e->gone = vis == VIEW_GONE;
    e->abs_left = my_x; e->abs_top = my_y;
    e->abs_right = my_x + (right - left);
    e->abs_bottom = my_y + (bottom - top);
    if (contains_ci(ci->name, "RecyclerView") ||
        contains_ci(ci->name, "ListView") ||
        contains_ci(ci->name, "GridView") ||
        contains_ci(ci->name, "AbsListView"))
      adapter_reason(e, "list_container", 30);
    else if (contains_ci(ci->name, "ViewPager"))
      adapter_reason(e, "pager_container", 15);
    if (visible_effective) adapter_reason(e, "visible_effective", 40);
    else if (e->gone) adapter_reason(e, "gone", -60);
    else adapter_reason(e, "not_visible", -25);
    int w = e->abs_right - e->abs_left, h = e->abs_bottom - e->abs_top;
    if (w >= 200 && h >= 200) adapter_reason(e, "large_on_screen_bounds", 20);
    else if (w > 0 && h > 0) adapter_reason(e, "has_bounds", 5);
    else adapter_reason(e, "zero_bounds", -15);
    if (e->abs_right <= 0 || e->abs_bottom <= 0 ||
        e->abs_left >= 4096 || e->abs_top >= 8192)
      adapter_reason(e, "off_screen", -30);
    if (e->item_count > 0)
      adapter_reason(e, "item_count_positive",
                     e->item_count > 30 ? 30 : (int)e->item_count);
    else if (e->item_count == 0)
      adapter_reason(e, "item_count_zero", -20);
    if (cc > 0) adapter_reason(e, "bound_children", 10);
    if (depth > 0) adapter_reason(e, "depth", -depth);
  }
  uint64_t child_arr = 0; int32_t child_count = -1;
  if (get_ref_field(addr, ci, "mChildren", &child_arr) && child_arr) {
    get_int_field(addr, ci, "mChildrenCount", &child_count);
    int32_t alen = 0; array_length(child_arr, &alen);
    if (child_count < 0 || child_count > alen) child_count = alen;
    for (int32_t i = 0; i < child_count && i < 1024; i++) {
      uint64_t c = 0; array_ref_at(child_arr, i, &c);
      if (c) adapter_search_walk(as, c, depth + 1,
                                 my_x - scroll_x, my_y - scroll_y,
                                 visible_effective);
    }
  }
}
static int adapter_entry_cmp(const void *a, const void *b) {
  const AdapterEntry *ea = (const AdapterEntry *)a;
  const AdapterEntry *eb = (const AdapterEntry *)b;
  if (eb->score != ea->score) return eb->score - ea->score;
  if (eb->data_size != ea->data_size)
    return eb->data_size > ea->data_size ? 1 : -1;
  return ea->depth - eb->depth;
}
/* Enumerate + score adapter views. Returns entry count; roots_count
 * and searched_views distinguish roots_empty from no-adapter pages. */
static int enumerate_adapter_views(JVal *req, AdapterSearch *as,
                                   int *roots_count) {
  memset(as, 0, sizeof(*as));
  char how[64] = ""; uint64_t wmg = 0; RootInfo *roots = NULL;
  int n = collect_roots(req, &roots, how, sizeof(how), &wmg);
  if (roots_count) *roots_count = n > 0 ? n : 0;
  if (n <= 0) { free(roots); return 0; }
  for (int i = 0; i < n; i++)
    if (roots[i].view_addr)
      adapter_search_walk(as, roots[i].view_addr, 0, 0, 0, 1);
  free(roots);
  for (int i = 0; i < as->nentries; i++) {
    AdapterEntry *e = &as->entries[i];
    CandList cl; memset(&cl, 0, sizeof(cl));
    cl.adapter_count = e->item_count;
    adapter_graph_search(&cl, e->adapter);
    for (int j = 0; j < cl.n; j++) {
      if (cl.items[j].score > 0 &&
          (cl.items[j].score > e->data_score ||
           (cl.items[j].score == e->data_score &&
            cl.items[j].size > e->data_size))) {
        e->data_score = cl.items[j].score;
        e->data_size = cl.items[j].size;
      }
    }
    free(cl.items);
    if (e->data_size > 0) {
      int bonus = e->data_score / 2;
      if (bonus > 40) bonus = 40;
      adapter_reason(e, "data_list_candidate", bonus);
      if (e->data_size >= 10) adapter_reason(e, "data_list_large", 10);
    } else if (e->data_size == 0) {
      adapter_reason(e, "data_list_empty", -10);
    } else {
      adapter_reason(e, "no_data_list_candidate", -15);
    }
  }
  if (as->nentries > 1)
    qsort(as->entries, (size_t)as->nentries, sizeof(AdapterEntry),
          adapter_entry_cmp);
  return as->nentries;
}
static void emit_adapter_entries(StrBuf *out, AdapterSearch *as,
                                 int chosen_index) {
  sb_add(out, ",\"adapters\":[");
  for (int i = 0; i < as->nentries; i++) {
    AdapterEntry *e = &as->entries[i];
    if (i) sb_add(out, ",");
    sb_addf(out, "{\"index\":%d,\"chosen\":%s,\"view_ref\":", i,
            i == chosen_index ? "true" : "false");
    emit_ref(out, e->view);
    sb_add(out, ",\"adapter_ref\":"); emit_ref(out, e->adapter);
    sb_add(out, ",\"view_class\":"); sb_json_str(out, e->view_class);
    sb_add(out, ",\"adapter_class\":"); sb_json_str(out, e->adapter_class);
    sb_addf(out, ",\"item_count\":%ld,\"data_size\":%ld,\"data_score\":%d,"
                 "\"child_count\":%d,\"depth\":%d,"
                 "\"visible_effective\":%s,\"gone\":%s,"
                 "\"bounds\":{\"abs_left\":%d,\"abs_top\":%d,"
                 "\"abs_right\":%d,\"abs_bottom\":%d},"
                 "\"score\":%d,\"reasons\":",
            e->item_count, e->data_size, e->data_score, e->children,
            e->depth, e->visible_effective ? "true" : "false",
            e->gone ? "true" : "false", e->abs_left, e->abs_top,
            e->abs_right, e->abs_bottom, e->score);
    sb_json_str(out, e->reasons);
    sb_add(out, "}");
  }
  sb_add(out, "]");
}
static void mode_extract_list(JVal *req, StrBuf *out) {
  uint64_t target = 0;
  char err[256];
  AdapterSearch search;
  int have_search = 0, roots_count = 0, chosen_index = -1;
  int has_ref = JANY(req, "ref", "target_ref", "object_ref", "addr",
                     "address", "target") != NULL;
  if (has_ref) {
    /* An explicit ref that is stale/malformed must NOT silently
     * fall back to some other adapter (wrong-list tap risk). */
    if (!request_ref(req, &target, err, sizeof(err))) {
      emit_error(out, "extract_list",
                 contains_ci(err, "stale") ? "stale_ref" : "bad_ref", err);
      return;
    }
  } else {
    int nentries = enumerate_adapter_views(req, &search, &roots_count);
    have_search = 1;
    if (nentries == 0) {
      /* Explicit no-adapter: a normal page state (WebView /
       * ScrollView / custom rendering), not an opaque failure. */
      long offset0 = clampl(jll(req, "offset", 0), 0, 100000000L);
      long limit0 = clampl(jll(req, "limit", 50), 1, 5000);
      begin_ok(out, "extract_list");
      sb_addf(out, ",\"adapter_status\":\"no_adapter\""
                   ",\"no_adapter_reason\":\"%s\""
                   ",\"source\":\"none\",\"degraded\":true"
                   ",\"total\":0,\"offset\":%ld,\"limit\":%ld"
                   ",\"items\":[],\"candidates\":[]"
                   ",\"adapter_views_found\":0"
                   ",\"roots_count\":%d,\"searched_views\":%d"
                   ",\"has_more\":false",
              roots_count == 0 ? "roots_empty" : "no_adapter_view_in_roots",
              offset0, limit0, roots_count, search.searched_views);
      emit_adapter_entries(out, &search, -1);
      sb_add(out, ",\"note\":\"no Recycler/List/Grid adapter view in "
                  "window roots; use live_view_tree/node_object_link\"");
      end_ok(out);
      return;
    }
    long want_index = jll(req, "adapter_index", -1);
    if (want_index >= nentries) {
      char msg[160];
      snprintf(msg, sizeof(msg),
               "adapter_index %ld out of range (%d adapter views found)",
               want_index, nentries);
      emit_error(out, "extract_list", "adapter_index_out_of_range", msg);
      return;
    }
    chosen_index = want_index >= 0 ? (int)want_index : 0;
    target = search.entries[chosen_index].view;
  }
  ClassInfo *tc = obj_class(target);
  if (!tc) {
    emit_error(out, "extract_list", "unreadable",
               "target_ref does not resolve to a known class");
    return;
  }
  long offset = clampl(jll(req, "offset", 0), 0, 100000000L);
  long limit = clampl(jll(req, "limit", 50), 1, 5000);
  int depth = clampi((int)jll(req, "depth", 2), 0, 6);
  /* Three entry routes: collection directly, View -> adapter, Adapter. */
  uint64_t view = 0, adapter = 0, direct_coll = 0;
  const char *route;
  if (coll_kind(tc) != COL_NONE && !class_is_subclass_of(tc, "android.view.View")) {
    direct_coll = target;
    route = "collection";
  } else if (class_is_subclass_of(tc, "android.view.View")) {
    view = target;
    route = "view_adapter";
    get_ref_field(view, tc, "mAdapter", &adapter);
    if (!adapter) {
      /* maybe a child row: walk to parent looking for an adapter view */
      uint64_t cur = view;
      for (int i = 0; i < 16 && cur; i++) {
        ClassInfo *cc = obj_class(cur);
        if (!cc) break;
        if (get_ref_field(cur, cc, "mAdapter", &adapter) && adapter) {
          view = cur;
          route = "view_parent_adapter";
          break;
        }
        uint64_t parent = 0;
        if (!get_ref_field(cur, cc, "mParent", &parent) || !parent) break;
        cur = parent;
      }
    }
  } else {
    adapter = target;
    route = "adapter";
  }
  CandList cl;
  memset(&cl, 0, sizeof(cl));
  cl.adapter_count = -1;
  ClassInfo *ac = adapter ? obj_class(adapter) : NULL;
  if (adapter && ac)
    cl.adapter_count = adapter_item_count(adapter, ac, view,
                                          view ? obj_class(view) : NULL);
  if (direct_coll) {
    score_candidate(&cl, direct_coll, tc, "target", "data", 0);
    if (cl.n) cl.items[0].score += 50;
  } else if (adapter && ac) {
    adapter_graph_search(&cl, adapter);
  }
  if (cl.n > 1) qsort(cl.items, (size_t)cl.n, sizeof(Candidate), cand_cmp);
  Candidate *best = NULL;
  for (int i = 0; i < cl.n; i++)
    if (cl.items[i].score > 0 && cl.items[i].size >= 0) { best = &cl.items[i]; break; }
  begin_ok(out, "extract_list");
  sb_add(out, ",\"target_ref\":"); emit_ref(out, target);
  sb_add(out, ",\"target_class\":"); sb_json_str(out, tc->name);
  sb_add(out, ",\"route\":"); sb_json_str(out, route);
  if (view) { sb_add(out, ",\"view_ref\":"); emit_ref(out, view); }
  if (adapter) {
    sb_add(out, ",\"adapter_ref\":"); emit_ref(out, adapter);
    sb_add(out, ",\"adapter_class\":");
    if (ac) sb_json_str(out, ac->name); else sb_add(out, "null");
  }
  sb_addf(out, ",\"adapter_count\":%ld", cl.adapter_count);
  if (have_search) {
    sb_addf(out, ",\"adapter_views_found\":%d,\"chosen_adapter_index\":%d"
                 ",\"roots_count\":%d,\"searched_views\":%d",
            search.nentries, chosen_index, roots_count,
            search.searched_views);
    emit_adapter_entries(out, &search, chosen_index);
  }
  sb_add(out, ",\"candidates\":[");
  int max_cand = clampi((int)jll(req, "max_candidates", 10), 1, 100);
  for (int i = 0; i < cl.n && i < max_cand; i++) {
    if (i) sb_add(out, ",");
    Candidate *c = &cl.items[i];
    sb_add(out, "{\"ref\":"); emit_ref(out, c->addr);
    sb_add(out, ",\"class\":"); sb_json_str(out, c->class_name);
    sb_add(out, ",\"path\":"); sb_json_str(out, c->path);
    sb_addf(out, ",\"size\":%ld,\"score\":%d,\"reasons\":", c->size, c->score);
    sb_json_str(out, c->reasons);
    sb_add(out, "}");
  }
  sb_add(out, "]");
  if (best) {
    ClassInfo *bc = obj_class(best->addr);
    sb_add(out, ",\"adapter_status\":\"ok\",\"source\":\"data_list\""
                ",\"degraded\":false,\"chosen\":{");
    sb_add(out, "\"ref\":"); emit_ref(out, best->addr);
    sb_add(out, ",\"class\":"); sb_json_str(out, best->class_name);
    sb_add(out, ",\"path\":"); sb_json_str(out, best->path);
    sb_addf(out, ",\"size\":%ld,\"score\":%d}", best->size, best->score);
    sb_addf(out, ",\"total\":%ld,\"offset\":%ld,\"limit\":%ld,\"items\":[",
            best->size, offset, limit);
    uint64_t *elems = NULL; long total = -1;
    int ne = bc ? coll_elements(best->addr, bc, coll_kind(bc), offset, limit,
                                &elems, &total) : 0;
    int is_map = bc && (coll_kind(bc) == COL_MAP_HASH || coll_kind(bc) == COL_TREEMAP);
    /* Per-item byte budget: one Preference/intent-heavy item must
     * not blow the output cap mid-JSON (settings adapter returned
     * invalid JSON). Oversized items degrade to a shallow stub. */
    long max_item_bytes = clampl(jll(req, "max_item_bytes", 49152),
                                 4096, 262144);
    int items_truncated = 0;
    for (int i = 0; i < ne; i++) {
      if (sb_over(out) || deadline_exceeded()) { items_truncated = 1; break; }
      if (i) sb_add(out, ",");
      sb_addf(out, "{\"index\":%ld,\"item\":", offset + i);
      if (!elems[i]) { sb_add(out, "null}"); continue; }
      StrBuf item_buf;
      sb_init(&item_buf, (size_t)max_item_bytes);
      if (is_map) {
        ClassInfo *ec = obj_class(elems[i]);
        uint64_t k = 0, v = 0;
        if (ec) { get_ref_field(elems[i], ec, "key", &k); get_ref_field(elems[i], ec, "value", &v); }
        sb_add(&item_buf, "{\"key\":");
        SerOpts o; memset(&o, 0, sizeof(o));
        o.depth = depth; o.max_fields = 32; o.max_elements = 32;
        if (k) serialize_value(&item_buf, k, &o); else sb_add(&item_buf, "null");
        sb_add(&item_buf, ",\"value\":");
        SerOpts o2; memset(&o2, 0, sizeof(o2));
        o2.depth = depth; o2.max_fields = 32; o2.max_elements = 32;
        if (v) serialize_value(&item_buf, v, &o2); else sb_add(&item_buf, "null");
        sb_add(&item_buf, "}");
      } else {
        SerOpts o; memset(&o, 0, sizeof(o));
        o.depth = depth; o.max_fields = 32; o.max_elements = 32;
        serialize_value(&item_buf, elems[i], &o);
      }
      if (item_buf.truncated || item_buf.len > (size_t)max_item_bytes) {
        ClassInfo *ec = obj_class(elems[i]);
        sb_add(out, "{\"ref\":"); emit_ref(out, elems[i]);
        sb_add(out, ",\"class\":");
        if (ec) sb_json_str(out, ec->name); else sb_add(out, "null");
        sb_addf(out, ",\"kind\":\"object\",\"truncated\":true"
                     ",\"truncated_reason\":\"item_too_large\""
                     ",\"max_item_bytes\":%ld}", max_item_bytes);
        items_truncated = 1;
      } else if (item_buf.s) {
        sb_add(out, item_buf.s);
      } else {
        sb_add(out, "null");
      }
      sb_free(&item_buf);
      sb_add(out, "}");
    }
    free(elems);
    sb_add(out, "]");
    sb_addf(out, ",\"has_more\":%s",
            (offset + ne < best->size) ? "true" : "false");
    if (items_truncated)
      sb_add(out, ",\"items_truncated\":true");
  } else {
    /* degraded: only what is currently bound on screen */
    sb_add(out, ",\"adapter_status\":\"bound_views_only\""
                ",\"no_adapter_reason\":\"adapter_without_data_list\""
                ",\"source\":\"bound_views\",\"degraded\":true,\"total\":0");
    sb_addf(out, ",\"offset\":%ld,\"limit\":%ld,\"items\":[", offset, limit);
    int count = 0;
    uint64_t *seen = (uint64_t *)calloc(4096, sizeof(uint64_t));
    int nseen = 0;
    if (view) bound_views_items(out, view, &count, offset, limit, 0, seen, &nseen);
    free(seen);
    sb_add(out, "]");
    sb_addf(out, ",\"bound_count\":%d,\"has_more\":false", count);
    if (!view)
      sb_add(out, ",\"note\":\"no data-list candidate found and no view "
                  "available for bound-view fallback\"");
  }
  end_ok(out);
  free(cl.items);
}

/* ------------------------------------------------------------------ */
/* Calibration: verify / re-derive the ART layout from a probe object  */
/* ------------------------------------------------------------------ */
typedef struct { StrBuf b; int first; } Diag;
static void diag_init(Diag *d) { sb_init(&d->b, 262144); d->first = 1; }
static void diag_add(Diag *d, const char *stage, int ok, const char *fmt, ...) {
  if (!d->first) sb_add(&d->b, ",");
  d->first = 0;
  sb_add(&d->b, "{\"stage\":"); sb_json_str(&d->b, stage);
  sb_addf(&d->b, ",\"ok\":%s,\"detail\":", ok ? "true" : "false");
  char tmp[1024];
  va_list ap; va_start(ap, fmt);
  vsnprintf(tmp, sizeof(tmp), fmt, ap);
  va_end(ap);
  sb_json_str(&d->b, tmp);
  sb_add(&d->b, "}");
}
static int string_plausible(const char *s, int len_chars) {
  if (!s) return 0;
  if (len_chars < 0 || len_chars > 100000) return 0;
  size_t n = strlen(s);
  if (len_chars == 0) return n == 0;
  if (n == 0) return 0;
  int printable = 0, total = 0;
  for (size_t i = 0; i < n; i++) {
    unsigned char c = (unsigned char)s[i];
    total++;
    if (c >= 0x20 && c != 0x7f) printable++;
    else if (c == '\n' || c == '\t' || c == '\r') printable++;
  }
  return total == 0 || printable * 10 >= total * 9;
}
/* String content with layout search (calibration-time, profile not yet
 * trusted).  Tries the profile offsets first, then neighbouring slots. */
static char *quick_string(uint64_t addr, size_t cap) {
  if (!addr || !addr_readable(addr)) return NULL;
  int len = -1;
  char *s = read_string_obj(addr, cap, &len);
  if (s && string_plausible(s, len)) return s;
  free(s);
  for (int count_off = 4; count_off <= 32; count_off += 4) {
    if (count_off == G.prof.string_count_off) continue;
    len = -1;
    s = read_string_at(addr, count_off, count_off + 8, cap, &len, NULL);
    if (s && len > 0 && len <= 4096 && string_plausible(s, len) &&
        (int)strlen(s) >= len / 2) return s;
    free(s);
  }
  return NULL;
}
/* Class name with layout search.  Returns 1 and fills dotted/desc. */
static int quick_class_name(uint64_t addr, char *dotted, size_t dcap,
                            char *desc, size_t descap) {
  if (dotted && dcap) dotted[0] = 0;
  if (desc && descap) desc[0] = 0;
  if (!addr || !addr_readable(addr)) return 0;
  ClassInfo *ci = load_class(addr);
  if (ci && ci->name[0]) {
    if (dotted) snprintf(dotted, dcap, "%s", ci->name);
    if (desc) snprintf(desc, descap, "%s", ci->desc);
    return 1;
  }
  unsigned char b[192];
  if (read_mem(addr, b, sizeof(b)) < 64) return 0;
  /* name_ string slot search */
  for (int off = 8; off <= 64; off += 4) {
    uint64_t ref = buf_ref(b, off);
    if (!ref || ref == addr) continue;
    char *s = quick_string(ref, 512);
    if (!s) continue;
    int ok = 0;
    if (desc_looks_valid(s)) {
      if (desc) snprintf(desc, descap, "%s", s);
      if (dotted) desc_to_dotted(s, dotted, dcap);
      ok = 1;
    } else if (strchr(s, '.') && !strchr(s, ' ') && strlen(s) < 300) {
      if (dotted) snprintf(dotted, dcap, "%s", s);
      ok = 1;
    }
    free(s);
    if (ok) return 1;
  }
  return 0;
}
/* Validate a DexCache candidate object; optionally report the offsets
 * of loader/location/dexfile slots that validated. */
static DexInfo *dexcache_validate(uint64_t cache, int *loader_off,
                                  int *location_off, int *dexfile_off,
                                  char *loc, size_t loccap) {
  if (loader_off) *loader_off = -1;
  if (location_off) *location_off = -1;
  if (dexfile_off) *dexfile_off = -1;
  if (loc && loccap) loc[0] = 0;
  if (!cache || !addr_readable(cache)) return NULL;
  unsigned char b[96];
  if (read_mem(cache, b, sizeof(b)) < 32) return NULL;
  DexInfo *found = NULL;
  /* dexfile native pointer slot: target struct's begin points at dex */
  for (int off = 8; off <= 48; off += 8) {
    uint64_t dexfile = untag(buf_u64(b, off));
    if (!dexfile || !addr_readable(dexfile)) continue;
    unsigned char df[64];
    if (read_mem(dexfile, df, sizeof(df)) < 40) continue;
    for (int boff = 0; boff <= 24; boff += 8) {
      uint64_t begin = untag(buf_u64(df, boff));
      if (!begin || !addr_readable(begin)) continue;
      uint32_t size = buf_u32(df, G.prof.dexfile_size_off < 60 ?
                                   G.prof.dexfile_size_off : 32);
      DexInfo *d = load_dex(begin, size);
      if (d) {
        /* prefer the profile slot when several validate */
        if (!found || off == G.prof.dexcache_dexfile_off) {
          found = d;
          if (dexfile_off) *dexfile_off = off;
          if (off == G.prof.dexcache_dexfile_off) break;
        }
      }
    }
    if (found && dexfile_off && *dexfile_off == G.prof.dexcache_dexfile_off) break;
  }
  if (!found) return NULL;
  /* location string slot */
  for (int off = 8; off <= 40; off += 4) {
    uint64_t ref = buf_ref(b, off);
    if (!ref) continue;
    char *s = quick_string(ref, 512);
    if (!s) continue;
    int path_like = strchr(s, '/') || ends_with(s, ".dex") ||
                    ends_with(s, ".apk") || ends_with(s, ".jar") ||
                    ends_with(s, ".odex") || ends_with(s, ".vdex");
    if (path_like) {
      if (location_off) *location_off = off;
      if (loc && loccap) snprintf(loc, loccap, "%s", s);
      free(s);
      if (off == G.prof.dexcache_location_off) break;
      continue;
    }
    free(s);
  }
  /* loader slot: null (boot) or a ClassLoader instance */
  for (int off = 8; off <= 32; off += 4) {
    uint64_t ref = buf_ref(b, off);
    if (!ref) {
      if (off == G.prof.dexcache_loader_off && loader_off) *loader_off = off;
      continue;
    }
    char name[256];
    if (quick_class_name(obj_klass_addr(ref), name, sizeof(name), NULL, 0) &&
        contains_ci(name, "ClassLoader")) {
      if (loader_off) *loader_off = off;
      break;
    }
  }
  return found;
}
/* Validate a length-prefixed ArtField array candidate. */
static int artfield_array_validate(uint64_t arr, uint64_t class_addr,
                                   DexInfo *dex, int *data_off_out,
                                   int *len_out, int *static_count,
                                   int *ref_i_count, int *ref_s_count) {
  if (data_off_out) *data_off_out = -1;
  if (len_out) *len_out = 0;
  if (static_count) *static_count = 0;
  if (ref_i_count) *ref_i_count = 0;
  if (ref_s_count) *ref_s_count = 0;
  if (!arr || !addr_readable(arr)) return 0;
  uint32_t len;
  if (!rd_u32(arr, &len) || len == 0 || len > 8192) return 0;
  int best_score = 0, best_data_off = -1;
  int best_static = 0, best_ref_i = 0, best_ref_s = 0;
  const int data_offs[2] = {4, 8};
  for (int t = 0; t < 2; t++) {
    int data_off = data_offs[t];
    int score = 0, statics = 0, ref_i = 0, ref_s = 0;
    uint32_t check = len > 256 ? 256 : len;
    for (uint32_t i = 0; i < check; i++) {
      unsigned char e[16];
      uint64_t ea = arr + (uint64_t)data_off + (uint64_t)i * 16;
      if (!read_full(ea, e, sizeof(e))) break;
      uint64_t decl = buf_ref(e, 0);
      uint32_t access = buf_u32(e, 4);
      uint32_t dex_idx = buf_u32(e, 8);
      uint32_t offset = buf_u32(e, 12);
      if (decl == class_addr) score += 3;
      else if (decl && addr_readable(decl)) score += 1;
      else score -= 3;
      if (!(access & ~0x0007ffffu)) score += 1; else score -= 2;
      if (dex && dex_idx < dex->field_ids_size) score += 2;
      else if (dex) score -= 2;
      if (offset < (1u << 20)) score += 1; else score -= 2;
      int is_static = (access & 0x8) != 0;
      if (is_static) statics++;
      if (dex && dex_idx < dex->field_ids_size) {
        char type[128];
        if (dex_field(dex, dex_idx, NULL, 0, type, sizeof(type), NULL, 0) &&
            type_is_ref(type)) {
          if (is_static) ref_s++; else ref_i++;
        }
      }
    }
    if (data_off == G.prof.artfield_array_data_off) score += 2;
    if (score > best_score) {
      best_score = score; best_data_off = data_off;
      best_static = statics; best_ref_i = ref_i; best_ref_s = ref_s;
    }
  }
  if (best_score < (int)len) return 0;
  if (data_off_out) *data_off_out = best_data_off;
  if (len_out) *len_out = (int)len;
  if (static_count) *static_count = best_static;
  if (ref_i_count) *ref_i_count = best_ref_i;
  if (ref_s_count) *ref_s_count = best_ref_s;
  return best_score;
}
static int methods_array_validate(uint64_t arr, uint64_t class_addr,
                                  DexInfo *dex) {
  if (!arr || !addr_readable(arr)) return 0;
  uint32_t len;
  if (!rd_u32(arr, &len) || len == 0 || len > 16384) return 0;
  const int entry_sizes[] = {32, 40, 24, 16, 48};
  int best = 0;
  for (size_t t = 0; t < sizeof(entry_sizes) / sizeof(entry_sizes[0]); t++) {
    int es = entry_sizes[t], score = 0;
    uint32_t check = len > 64 ? 64 : len;
    for (uint32_t i = 0; i < check; i++) {
      unsigned char e[16];
      uint64_t ea = arr + 4 + (uint64_t)i * (uint64_t)es;
      if (!read_full(ea, e, sizeof(e))) break;
      uint64_t decl = buf_ref(e, 0);
      uint32_t access = buf_u32(e, 4);
      uint32_t dex_idx = buf_u32(e, 8);
      if (decl == class_addr) score += 3;
      else score -= 2;
      if (!(access & ~0x0007ffffu)) score += 1;
      if (dex && dex_idx < dex->method_ids_size) score += 2;
      else if (dex) score -= 1;
    }
    if (score > best) best = score;
  }
  return best >= (int)(len > 64 ? 64 : len) * 3 ? best : 0;
}
enum {
  CF_LOADER, CF_COMPONENT, CF_DEXCACHE, CF_EXT, CF_IFTABLE, CF_NAME,
  CF_SUPER, CF_VTABLE, CF_IFIELDS, CF_METHODS, CF_ACCESS, CF_FLAGS,
  CF_CLASS_SIZE, CF_COPIED, CF_DEX_DEF, CF_DEX_TYPE, CF_NUM_REF_I,
  CF_NUM_REF_S, CF_OBJECT_SIZE, CF_PRIMITIVE, CF_REF_OFFSETS, CF_STATUS,
  CF_SFIELDS, CF_COUNT
};
static const char *const kClassFieldNames[CF_COUNT] = {
  "class_loader_off", "class_component_off", "class_dex_cache_off",
  "class_ext_data_off", "class_if_table_off", "class_name_off",
  "class_super_off", "class_vtable_off", "class_ifields_off",
  "class_methods_off", "class_access_off", "class_flags_off",
  "class_size_off", "class_copied_methods_off", "class_dex_def_off",
  "class_dex_type_off", "class_num_ref_i_off", "class_num_ref_s_off",
  "class_object_size_off", "class_primitive_off", "class_ref_offsets_off",
  "class_status_off", "class_sfields_off"
};
static int class_field_default(int cf) {
  Profile *p = &G.prof;
  switch (cf) {
    case CF_LOADER: return p->class_loader_off;
    case CF_COMPONENT: return p->class_component_off;
    case CF_DEXCACHE: return p->class_dex_cache_off;
    case CF_EXT: return p->class_ext_data_off;
    case CF_IFTABLE: return p->class_if_table_off;
    case CF_NAME: return p->class_name_off;
    case CF_SUPER: return p->class_super_off;
    case CF_VTABLE: return p->class_vtable_off;
    case CF_IFIELDS: return p->class_ifields_off;
    case CF_METHODS: return p->class_methods_off;
    case CF_ACCESS: return p->class_access_off;
    case CF_FLAGS: return p->class_flags_off;
    case CF_CLASS_SIZE: return p->class_size_off;
    case CF_COPIED: return p->class_copied_methods_off;
    case CF_DEX_DEF: return p->class_dex_def_off;
    case CF_DEX_TYPE: return p->class_dex_type_off;
    case CF_NUM_REF_I: return p->class_num_ref_i_off;
    case CF_NUM_REF_S: return p->class_num_ref_s_off;
    case CF_OBJECT_SIZE: return p->class_object_size_off;
    case CF_PRIMITIVE: return p->class_primitive_off;
    case CF_REF_OFFSETS: return p->class_ref_offsets_off;
    case CF_STATUS: return p->class_status_off;
    case CF_SFIELDS: return p->class_sfields_off;
    default: return -1;
  }
}
static void class_field_set(Profile *p, int cf, int v) {
  switch (cf) {
    case CF_LOADER: p->class_loader_off = v; break;
    case CF_COMPONENT: p->class_component_off = v; break;
    case CF_DEXCACHE: p->class_dex_cache_off = v; break;
    case CF_EXT: p->class_ext_data_off = v; break;
    case CF_IFTABLE: p->class_if_table_off = v; break;
    case CF_NAME: p->class_name_off = v; break;
    case CF_SUPER: p->class_super_off = v; break;
    case CF_VTABLE: p->class_vtable_off = v; break;
    case CF_IFIELDS: p->class_ifields_off = v; break;
    case CF_METHODS: p->class_methods_off = v; break;
    case CF_ACCESS: p->class_access_off = v; break;
    case CF_FLAGS: p->class_flags_off = v; break;
    case CF_CLASS_SIZE: p->class_size_off = v; break;
    case CF_COPIED: p->class_copied_methods_off = v; break;
    case CF_DEX_DEF: p->class_dex_def_off = v; break;
    case CF_DEX_TYPE: p->class_dex_type_off = v; break;
    case CF_NUM_REF_I: p->class_num_ref_i_off = v; break;
    case CF_NUM_REF_S: p->class_num_ref_s_off = v; break;
    case CF_OBJECT_SIZE: p->class_object_size_off = v; break;
    case CF_PRIMITIVE: p->class_primitive_off = v; break;
    case CF_REF_OFFSETS: p->class_ref_offsets_off = v; break;
    case CF_STATUS: p->class_status_off = v; break;
    case CF_SFIELDS: p->class_sfields_off = v; break;
  }
}
/* Evaluate one Class object: for each layout field, the offset whose
 * contents validate, with a strength (0 none, 1 weak/default-consistent,
 * 2 strong content match, 3 exact expected-value match). */
typedef struct {
  int off[CF_COUNT];
  int strength[CF_COUNT];
  DexInfo *dex;
  uint64_t dex_cache_addr;
  int dexcache_loader_off, dexcache_location_off, dexcache_dexfile_off;
  int ifields_len, ifields_data_off, static_in_ifields;
  int ref_i_count, ref_s_count;
} ClassEval;
static void eval_class(uint64_t addr, const char *expected_desc,
                       const char *expected_super,
                       uint64_t expected_component,
                       int expected_object_size,
                       const int *ref_field_offsets, int n_ref_fields,
                       ClassEval *ev) {
  memset(ev, 0, sizeof(*ev));
  for (int i = 0; i < CF_COUNT; i++) { ev->off[i] = -1; }
  ev->dexcache_loader_off = ev->dexcache_location_off = ev->dexcache_dexfile_off = -1;
  unsigned char b[192];
  memset(b, 0, sizeof(b));
  if (read_mem(addr, b, sizeof(b)) < 64) return;
  Profile *p = &G.prof;
  /* dex cache slot */
  for (int off = 8; off <= 64; off += 4) {
    uint64_t ref = buf_ref(b, off);
    if (!ref) continue;
    int lo, lco, dfo;
    DexInfo *d = dexcache_validate(ref, &lo, &lco, &dfo, NULL, 0);
    if (d) {
      int s = (off == p->class_dex_cache_off) ? 3 : 2;
      if (s > ev->strength[CF_DEXCACHE]) {
        ev->off[CF_DEXCACHE] = off; ev->strength[CF_DEXCACHE] = s;
        ev->dex = d; ev->dex_cache_addr = ref;
        ev->dexcache_loader_off = lo;
        ev->dexcache_location_off = lco;
        ev->dexcache_dexfile_off = dfo;
      }
    }
  }
  /* dex type slot */
  if (ev->dex && expected_desc) {
    for (int off = 8; off <= 128; off += 4) {
      uint32_t v = buf_u32(b, off);
      if (v >= ev->dex->type_ids_size) continue;
      char desc[512];
      if (dex_type_desc(ev->dex, v, desc, sizeof(desc)) &&
          strcmp(desc, expected_desc) == 0) {
        int s = (off == p->class_dex_type_off) ? 3 : 2;
        if (s > ev->strength[CF_DEX_TYPE]) {
          ev->off[CF_DEX_TYPE] = off; ev->strength[CF_DEX_TYPE] = s;
        }
      }
    }
  }
  /* name slot */
  for (int off = 8; off <= 64; off += 4) {
    uint64_t ref = buf_ref(b, off);
    if (!ref) {
      if (off == p->class_name_off && ev->strength[CF_NAME] < 1) {
        ev->off[CF_NAME] = off; ev->strength[CF_NAME] = 1;
      }
      continue;
    }
    char *s = quick_string(ref, 512);
    if (!s) continue;
    int match = expected_desc &&
                (strcmp(s, expected_desc) == 0 ||
                 (desc_looks_valid(s) && strcmp(s, expected_desc) == 0));
    if (!match && expected_desc) {
      char dotted[512];
      desc_to_dotted(expected_desc, dotted, sizeof(dotted));
      match = strcmp(s, dotted) == 0;
    }
    if (match) {
      int st = (off == p->class_name_off) ? 3 : 2;
      if (st > ev->strength[CF_NAME]) {
        ev->off[CF_NAME] = off; ev->strength[CF_NAME] = st;
      }
    }
    free(s);
  }
  /* super slot */
  if (expected_super) {
    for (int off = 8; off <= 64; off += 4) {
      uint64_t ref = buf_ref(b, off);
      if (!ref) {
        if (expected_super[0] == 0 && off == p->class_super_off) {
          ev->off[CF_SUPER] = off; ev->strength[CF_SUPER] = 2;
        }
        continue;
      }
      char name[512], desc[512];
      if (quick_class_name(ref, name, sizeof(name), desc, sizeof(desc)) &&
          strcmp(name, expected_super) == 0) {
        int st = (off == p->class_super_off) ? 3 : 2;
        if (st > ev->strength[CF_SUPER]) {
          ev->off[CF_SUPER] = off; ev->strength[CF_SUPER] = st;
        }
      }
    }
  }
  /* loader slot */
  for (int off = 8; off <= 48; off += 4) {
    uint64_t ref = buf_ref(b, off);
    if (!ref) {
      if (off == p->class_loader_off && ev->strength[CF_LOADER] < 1) {
        ev->off[CF_LOADER] = off; ev->strength[CF_LOADER] = 1;
      }
      continue;
    }
    char name[256];
    if (quick_class_name(obj_klass_addr(ref), name, sizeof(name), NULL, 0) &&
        contains_ci(name, "ClassLoader")) {
      int st = (off == p->class_loader_off) ? 3 : 2;
      if (st > ev->strength[CF_LOADER]) {
        ev->off[CF_LOADER] = off; ev->strength[CF_LOADER] = st;
      }
    }
  }
  /* component slot */
  if (expected_component) {
    for (int off = 8; off <= 48; off += 4) {
      if (buf_ref(b, off) == expected_component) {
        int st = (off == p->class_component_off) ? 3 : 2;
        if (st > ev->strength[CF_COMPONENT]) {
          ev->off[CF_COMPONENT] = off; ev->strength[CF_COMPONENT] = st;
        }
      }
    }
  } else if (buf_ref(b, p->class_component_off) == 0) {
    ev->off[CF_COMPONENT] = p->class_component_off;
    ev->strength[CF_COMPONENT] = 1;
  }
  /* ifields / sfields / methods native-pointer slots */
  uint64_t ifields_ptr = 0;
  uint64_t field_array_ptrs[4] = {0, 0, 0, 0};
  int n_field_arrays = 0;
  for (int off = 8; off <= 128; off += 8) {
    uint64_t ptr = untag(buf_u64(b, off));
    if (!ptr || !addr_readable(ptr)) continue;
    int data_off, len, statics, ref_i, ref_s;
    int score = artfield_array_validate(ptr, addr, ev->dex, &data_off, &len,
                                        &statics, &ref_i, &ref_s);
    if (score > 0) {
      if (n_field_arrays < 4) field_array_ptrs[n_field_arrays++] = ptr;
      /* a pure-static array is sfields; a mixed/instance array is ifields */
      int is_ifields = !(statics > 0 && statics == len);
      int cf = is_ifields ? CF_IFIELDS : CF_SFIELDS;
      int st = (off == class_field_default(cf)) ? 3 : 2;
      if (st > ev->strength[cf]) {
        ev->off[cf] = off; ev->strength[cf] = st;
        if (cf == CF_IFIELDS) {
          ifields_ptr = ptr;
          ev->ifields_len = len;
          ev->ifields_data_off = data_off;
          ev->static_in_ifields = statics;
          ev->ref_i_count = ref_i;
          ev->ref_s_count = ref_s;
        }
      }
    }
  }
  for (int off = 8; off <= 128; off += 8) {
    uint64_t ptr = untag(buf_u64(b, off));
    if (!ptr || ptr == ifields_ptr || !addr_readable(ptr)) continue;
    int is_field_array = 0;
    for (int q = 0; q < n_field_arrays; q++)
      if (field_array_ptrs[q] == ptr) is_field_array = 1;
    if (is_field_array) continue;
    if (methods_array_validate(ptr, addr, ev->dex) > 0) {
      int st = (off == p->class_methods_off) ? 3 : 2;
      if (st > ev->strength[CF_METHODS]) {
        ev->off[CF_METHODS] = off; ev->strength[CF_METHODS] = st;
      }
    }
  }
  /* vtable / iftable: reference to a pointer-array-like object */
  const struct { int cf; int def; } arr_slots[] = {
    {CF_VTABLE, p->class_vtable_off}, {CF_IFTABLE, p->class_if_table_off}
  };
  for (size_t t = 0; t < 2; t++) {
    int cf = arr_slots[t].cf, def = arr_slots[t].def;
    uint64_t ref = buf_ref(b, def);
    if (!ref) {
      ev->off[cf] = def; ev->strength[cf] = 1;
    } else {
      int32_t len = -1;
      if (array_length(ref, &len) && len >= 0 && len < 65536) {
        ev->off[cf] = def; ev->strength[cf] = 2;
      }
    }
  }
  if (buf_ref(b, p->class_ext_data_off) == 0 ||
      addr_readable(buf_ref(b, p->class_ext_data_off))) {
    ev->off[CF_EXT] = p->class_ext_data_off;
    ev->strength[CF_EXT] = 1;
  }
  /* numeric slots */
  struct { int cf; int def; } nums[] = {
    {CF_ACCESS, p->class_access_off}, {CF_FLAGS, p->class_flags_off},
    {CF_CLASS_SIZE, p->class_size_off}, {CF_COPIED, p->class_copied_methods_off},
    {CF_OBJECT_SIZE, p->class_object_size_off},
    {CF_PRIMITIVE, p->class_primitive_off}, {CF_STATUS, p->class_status_off},
    {CF_REF_OFFSETS, p->class_ref_offsets_off},
  };
  for (size_t t = 0; t < sizeof(nums) / sizeof(nums[0]); t++) {
    int cf = nums[t].cf, def = nums[t].def;
    uint32_t v = buf_u32(b, def);
    int plausible = 0, strong = 0;
    switch (cf) {
      case CF_ACCESS:
        plausible = !(v & ~0x0007ffffu) && (v & 0x7) != 0;
        strong = plausible && (v & 0x1); /* public */
        break;
      case CF_FLAGS: plausible = v < 0x10000; break;
      case CF_CLASS_SIZE: plausible = v >= 64 && v <= 4096 && (v & 7) == 0; break;
      case CF_COPIED: plausible = v <= 65536; break;
      case CF_OBJECT_SIZE:
        plausible = v <= (16u << 20);
        strong = expected_object_size > 0 && (int)v == expected_object_size;
        if (expected_object_size > 0 && !strong) {
          /* search for the exact expected size elsewhere */
          for (int off = 8; off <= 128; off += 4)
            if ((int)buf_u32(b, off) == expected_object_size &&
                ev->strength[cf] < 2) {
              ev->off[cf] = off; ev->strength[cf] = 2;
            }
        }
        break;
      case CF_PRIMITIVE: plausible = v == 0; break;
      case CF_STATUS: plausible = v <= 64; strong = v >= 10 && v <= 20; break;
      case CF_REF_OFFSETS: {
        if (ref_field_offsets && n_ref_fields > 0) {
          uint32_t bitmap4 = 0, bitmap8 = 0;
          for (int i = 0; i < n_ref_fields; i++) {
            if (ref_field_offsets[i] / 4 < 32) bitmap4 |= 1u << (ref_field_offsets[i] / 4);
            if (ref_field_offsets[i] / 8 < 32) bitmap8 |= 1u << (ref_field_offsets[i] / 8);
          }
          strong = (v == bitmap4 || v == bitmap8);
          plausible = strong || v != 0;
          if (!strong) {
            for (int off = 8; off <= 128; off += 4) {
              uint32_t w = buf_u32(b, off);
              if ((w == bitmap4 || w == bitmap8) && ev->strength[cf] < 2) {
                ev->off[cf] = off; ev->strength[cf] = 2;
              }
            }
          }
        } else plausible = 1;
        break;
      }
    }
    if (plausible && ev->strength[cf] < (strong ? 3 : 1)) {
      ev->off[cf] = def;
      ev->strength[cf] = strong ? 3 : 1;
    }
  }
  /* dex_def slot: index whose class_def points back at our dex type */
  if (ev->dex && ev->off[CF_DEX_TYPE] >= 0) {
    uint32_t my_type = buf_u32(b, ev->off[CF_DEX_TYPE]);
    for (int off = 8; off <= 128; off += 4) {
      uint32_t v = buf_u32(b, off);
      if (v >= ev->dex->class_defs_size) continue;
      unsigned char def[32];
      if (!read_full(ev->dex->begin + ev->dex->class_defs_off + (uint64_t)v * 32,
                     def, sizeof(def))) continue;
      if (buf_u32(def, 0) == my_type) {
        int st = (off == p->class_dex_def_off) ? 3 : 2;
        if (st > ev->strength[CF_DEX_DEF]) {
          ev->off[CF_DEX_DEF] = off; ev->strength[CF_DEX_DEF] = st;
        }
      }
    }
  }
  /* num_ref_i / num_ref_s slots: values equal the ArtField counts */
  if (ev->ifields_len > 0) {
    const struct { int cf; int def; int want; } counts[] = {
      {CF_NUM_REF_I, p->class_num_ref_i_off, ev->ref_i_count},
      {CF_NUM_REF_S, p->class_num_ref_s_off, ev->ref_s_count},
    };
    for (size_t t = 0; t < 2; t++) {
      if ((int)buf_u32(b, counts[t].def) == counts[t].want) {
        ev->off[counts[t].cf] = counts[t].def;
        ev->strength[counts[t].cf] = 3;
      } else {
        for (int off = 8; off <= 128; off += 4)
          if ((int)buf_u32(b, off) == counts[t].want &&
              counts[t].want > 0 && ev->strength[counts[t].cf] < 2) {
            ev->off[counts[t].cf] = off;
            ev->strength[counts[t].cf] = 2;
          }
      }
    }
  }
}

typedef struct {
  uint64_t instance, klass;
  int score;
  int magic_a_off, magic_b_off, sentinel_off;
  int ascii_off, chinese_off, class_name_off, array_off, wm_off, wmg_off;
  uint64_t ascii, chinese, class_name_str, array, wm, wmg;
  int max_field_end;
} ProbeHit;
static int scan_magic_candidates(uint64_t **out, int *n_out, long *scanned,
                                 int *static_hits) {
  *out = NULL; *n_out = 0; *scanned = 0; *static_hits = 0;
  int cap = 0;
  const size_t CHUNK = 256 * 1024;
  unsigned char *buf = (unsigned char *)malloc(CHUNK);
  if (!buf) return 0;
  for (int ri = 0; ri < G.nreg; ri++) {
    Region *r = &G.regs[ri];
    if (r->perms[0] != 'r') continue;
    if (!(r->kind == R_MAIN || r->kind == R_ALLOC || r->kind == R_LARGE ||
          r->kind == R_NONMOVING || r->kind == R_ZYGOTE ||
          r->kind == R_ANON_RW)) continue;
    for (uint64_t pos = r->start; pos + 8 <= r->end;) {
      if (deadline_exceeded()) { free(buf); return *n_out; }
      size_t want = CHUNK;
      if (pos + want > r->end) want = (size_t)(r->end - pos);
      ssize_t got = read_chunk(pos, buf, want);
      if (got <= 0) { pos += want; continue; }
      *scanned += got;
      size_t step = (size_t)got > 8 ? (size_t)got - 8 : (size_t)got;
      if (pos + (uint64_t)got >= r->end) step = (size_t)got;
      for (size_t off = 0; off + 8 <= (size_t)got && off < step; off += 8) {
        uint64_t v;
        memcpy(&v, buf + off, 8);
        if (v == PROBE_MAGIC_A) {
          if (*n_out < 256) {
            if (*n_out >= cap) {
              cap = cap ? cap * 2 : 32;
              uint64_t *na = (uint64_t *)realloc(*out, sizeof(uint64_t) * (size_t)cap);
              if (!na) { free(buf); return *n_out; }
              *out = na;
            }
            (*out)[(*n_out)++] = pos + off;
          }
        } else if (v == PROBE_STATIC_MAGIC) {
          (*static_hits)++;
        }
      }
      if ((size_t)got < want) break;
      pos += step;
    }
  }
  free(buf);
  return *n_out;
}
static void evaluate_probe_candidate(uint64_t magic_a_addr, ProbeHit *best) {
  for (int back = 8; back <= 256; back += 8) {
    uint64_t start = magic_a_addr - (uint64_t)back;
    uint64_t klass = 0;
    if (!rd_ref(start + (uint64_t)G.prof.klass_off, &klass) || !klass) continue;
    char name[512], desc[512];
    if (!quick_class_name(klass, name, sizeof(name), desc, sizeof(desc)))
      continue;
    if (strcmp(name, PROBE_CLASS_DOTTED) != 0 &&
        strcmp(desc, PROBE_CLASS_DESC) != 0) continue;
    unsigned char b[512];
    memset(b, 0, sizeof(b));
    ssize_t got = read_mem(start, b, sizeof(b));
    if (got < 64) continue;
    ProbeHit hit;
    memset(&hit, 0, sizeof(hit));
    hit.instance = start; hit.klass = klass;
    hit.magic_a_off = hit.magic_b_off = hit.sentinel_off = -1;
    hit.ascii_off = hit.chinese_off = hit.class_name_off = -1;
    hit.array_off = hit.wm_off = hit.wmg_off = -1;
    hit.score = 40; /* klass resolves to the probe class */
    for (int off = 8; off + 8 <= got; off += 4) {
      uint64_t v64 = buf_u64(b, off);
      uint32_t v32 = buf_u32(b, off);
      if (v64 == PROBE_MAGIC_A && hit.magic_a_off < 0) {
        hit.magic_a_off = off; hit.score += 20;
        if (off + 8 > hit.max_field_end) hit.max_field_end = off + 8;
      } else if (v64 == PROBE_MAGIC_B && hit.magic_b_off < 0) {
        hit.magic_b_off = off; hit.score += 20;
        if (off + 8 > hit.max_field_end) hit.max_field_end = off + 8;
      }
      if (v32 == PROBE_SENTINEL && hit.sentinel_off < 0) {
        hit.sentinel_off = off; hit.score += 10;
        if (off + 4 > hit.max_field_end) hit.max_field_end = off + 4;
      }
      uint64_t ref = buf_ref(b, off);
      if (!ref || ref == start || !addr_readable(ref)) continue;
      /* String[] probe array: validate by content (array class names
       * often do not resolve through dex). */
      if (hit.array_off < 0) {
        int32_t alen = -1;
        if (array_length(ref, &alen) && alen == 3) {
          const char *want[3] = {"MUSE", "ART", "PROBE"};
          int all = 1;
          for (int i = 0; i < 3; i++) {
            uint64_t e = 0; char *es = NULL;
            if (array_ref_at(ref, i, &e) && e) es = quick_string(e, 64);
            if (!es || strcmp(es, want[i]) != 0) all = 0;
            free(es);
          }
          if (all) {
            hit.array_off = off; hit.array = ref; hit.score += 15;
            if (off + 4 > hit.max_field_end) hit.max_field_end = off + 4;
            continue;
          }
        }
      }
      char *s = quick_string(ref, 512);
      if (s) {
        if (strcmp(s, PROBE_ASCII) == 0 && hit.ascii_off < 0) {
          hit.ascii_off = off; hit.ascii = ref; hit.score += 20;
          if (off + 4 > hit.max_field_end) hit.max_field_end = off + 4;
        } else if (strcmp(s, PROBE_CHINESE) == 0 && hit.chinese_off < 0) {
          hit.chinese_off = off; hit.chinese = ref; hit.score += 20;
          if (off + 4 > hit.max_field_end) hit.max_field_end = off + 4;
        } else if ((strcmp(s, PROBE_CLASS_DOTTED) == 0 ||
                    strcmp(s, PROBE_CLASS_DESC) == 0) &&
                   hit.class_name_off < 0) {
          hit.class_name_off = off; hit.class_name_str = ref; hit.score += 10;
          if (off + 4 > hit.max_field_end) hit.max_field_end = off + 4;
        }
        free(s);
        continue;
      }
      char cname[512], cdesc[512];
      if (!quick_class_name(obj_klass_addr(ref), cname, sizeof(cname),
                            cdesc, sizeof(cdesc))) continue;
      if ((strcmp(cdesc, "[Ljava/lang/String;") == 0 ||
           strcmp(cname, "java.lang.String[]") == 0) && hit.array_off < 0) {
        hit.array_off = off; hit.array = ref; hit.score += 15;
        if (off + 4 > hit.max_field_end) hit.max_field_end = off + 4;
      } else if (strcmp(cname, "android.view.WindowManagerGlobal") == 0 &&
                 hit.wmg_off < 0) {
        hit.wmg_off = off; hit.wmg = ref; hit.score += 15;
        if (off + 4 > hit.max_field_end) hit.max_field_end = off + 4;
      } else if (contains_ci(cname, "WindowManager") && hit.wm_off < 0) {
        hit.wm_off = off; hit.wm = ref; hit.score += 10;
        if (off + 4 > hit.max_field_end) hit.max_field_end = off + 4;
      }
    }
    if (hit.score > best->score) *best = hit;
  }
}
static int java_string_hash(const char *utf8) {
  /* hash over UTF-16 code units; good enough for the ASCII probe */
  uint32_t h = 0;
  const unsigned char *p = (const unsigned char *)utf8;
  while (*p) {
    uint32_t cp;
    if (*p < 0x80) { cp = *p; p++; }
    else if ((*p & 0xe0) == 0xc0) { cp = ((*p & 0x1f) << 6) | (p[1] & 0x3f); p += 2; }
    else if ((*p & 0xf0) == 0xe0) {
      cp = ((*p & 0x0f) << 12) | ((p[1] & 0x3f) << 6) | (p[2] & 0x3f); p += 3;
    } else { cp = 0xfffd; p++; }
    if (cp >= 0x10000) {
      h = h * 31u + (0xd800u + ((cp - 0x10000) >> 10));
      h = h * 31u + (0xdc00u + ((cp - 0x10000) & 0x3ff));
    } else h = h * 31u + cp;
  }
  return (int32_t)h;
}
static void mode_calibrate(JVal *req, StrBuf *out) {
  (void)req;
  Diag diag;
  diag_init(&diag);
  Profile prof;
  profile_defaults(&prof);
  /* Start from defaults unless the caller supplied a prior profile to
   * verify; discovered offsets overwrite either way. */
  JVal *prior = jget(req, "profile");
  if (prior) profile_load(&prof, prior);
  G.prof = prof;
  reset_caches();
  long scanned = 0;
  int static_hits = 0, ncand = 0;
  uint64_t *cands = NULL;
  scan_magic_candidates(&cands, &ncand, &scanned, &static_hits);
  diag_add(&diag, "maps", G.nreg > 0, "%d regions mapped", G.nreg);
  diag_add(&diag, "magic_scan", ncand > 0,
           "scanned %ld bytes, %d magicA candidates, %d static-magic hits",
           scanned, ncand, static_hits);
  ProbeHit hit;
  memset(&hit, 0, sizeof(hit));
  hit.magic_a_off = -1;
  for (int i = 0; i < ncand && !deadline_exceeded(); i++)
    evaluate_probe_candidate(cands[i], &hit);
  free(cands);
  int core_ok = hit.instance && hit.magic_a_off >= 0 && hit.magic_b_off >= 0 &&
                hit.ascii && hit.chinese;
  diag_add(&diag, "probe_instance", core_ok,
           "score=%d instance=0x%" PRIx64 " klass=0x%" PRIx64
           " magicA@%d magicB@%d sentinel@%d ascii@%d chinese@%d "
           "className@%d array@%d wm@%d wmg@%d",
           hit.score, hit.instance, hit.klass, hit.magic_a_off,
           hit.magic_b_off, hit.sentinel_off, hit.ascii_off,
           hit.chinese_off, hit.class_name_off, hit.array_off,
           hit.wm_off, hit.wmg_off);
  if (!core_ok) {
    sb_add(out, "{\"ok\":false,\"mode\":\"calibrate\"");
    sb_addf(out, ",\"pid\":%d,\"starttime\":%lld", G.pid, G.starttime);
    sb_add(out, ",\"error\":{\"code\":\"probe_not_found\",\"message\":");
    sb_json_str(out, "InspectProbe instance not found in target process; "
                     "companion must instantiate com.muse.agent.a11y."
                     "InspectProbe (static instance) in the calibration "
                     "process before calibrate");
    sb_add(out, "},\"profile\":");
    profile_emit(out, &prof);
    sb_add(out, ",\"profile_partial\":true,\"diag\":[");
    if (diag.b.s) sb_add(out, diag.b.s);
    sb_addf(out, "],\"elapsed_ms\":%lld}",
            (long long)(now_ms() - G.req_start_ms));
    sb_free(&diag.b);
    return;
  }
  uint64_t string_class = obj_klass_addr(hit.ascii);
  uint64_t array_class = hit.array ? obj_klass_addr(hit.array) : 0;
  uint64_t wmg_class = hit.wmg ? obj_klass_addr(hit.wmg) : 0;
  int expected_obj_size = (hit.max_field_end + 7) & ~7;
  int ref_offsets_arr[8];
  int n_ref = 0;
  const int ref_candidates[] = {hit.ascii_off, hit.chinese_off,
                                hit.class_name_off, hit.array_off,
                                hit.wm_off, hit.wmg_off};
  for (size_t i = 0; i < sizeof(ref_candidates) / sizeof(ref_candidates[0]); i++)
    if (ref_candidates[i] >= 0) ref_offsets_arr[n_ref++] = ref_candidates[i];
  /* ---- class layout consensus over several known classes ---- */
  struct {
    uint64_t addr;
    const char *desc;
    const char *super;
    uint64_t component;
    int obj_size;
    const char *label;
  } classes[] = {
    {hit.klass, PROBE_CLASS_DESC, "java.lang.Object", 0, expected_obj_size, "probe"},
    {string_class, "Ljava/lang/String;", "java.lang.Object", 0, 0, "String"},
    {wmg_class, "Landroid/view/WindowManagerGlobal;", "java.lang.Object", 0, 0, "WMG"},
    {array_class, "[Ljava/lang/String;", "java.lang.Object", string_class, 0, "String[]"},
  };
  int vote_score[CF_COUNT][160];
  int vote_strength[CF_COUNT];
  memset(vote_score, 0, sizeof(vote_score));
  memset(vote_strength, 0, sizeof(vote_strength));
  ClassEval probe_ev;
  memset(&probe_ev, 0, sizeof(probe_ev));
  int dexcache_loader = -1, dexcache_location = -1, dexcache_dexfile = -1;
  for (size_t i = 0; i < sizeof(classes) / sizeof(classes[0]); i++) {
    if (!classes[i].addr) continue;
    ClassEval ev;
    eval_class(classes[i].addr, classes[i].desc, classes[i].super,
               classes[i].component, classes[i].obj_size,
               i == 0 ? ref_offsets_arr : NULL, i == 0 ? n_ref : 0, &ev);
    if (i == 0) probe_ev = ev;
    if (ev.dexcache_loader_off >= 0 && dexcache_loader < 0)
      dexcache_loader = ev.dexcache_loader_off;
    if (ev.dexcache_location_off >= 0 && dexcache_location < 0)
      dexcache_location = ev.dexcache_location_off;
    if (ev.dexcache_dexfile_off >= 0 && dexcache_dexfile < 0)
      dexcache_dexfile = ev.dexcache_dexfile_off;
    for (int cf = 0; cf < CF_COUNT; cf++) {
      if (ev.off[cf] >= 0 && ev.off[cf] < 160) {
        vote_score[cf][ev.off[cf]] += ev.strength[cf] * 10 +
          (ev.off[cf] == class_field_default(cf) ? 1 : 0);
        if (ev.strength[cf] > vote_strength[cf])
          vote_strength[cf] = ev.strength[cf];
      }
    }
    diag_add(&diag, "class_offsets", ev.strength[CF_DEXCACHE] >= 2,
             "%s class=0x%" PRIx64 " dexcache@%d(s%d) dex_type@%d(s%d) "
             "super@%d(s%d) ifields@%d(s%d,len=%d,statics=%d) methods@%d(s%d)",
             classes[i].label, classes[i].addr, ev.off[CF_DEXCACHE],
             ev.strength[CF_DEXCACHE], ev.off[CF_DEX_TYPE],
             ev.strength[CF_DEX_TYPE], ev.off[CF_SUPER],
             ev.strength[CF_SUPER], ev.off[CF_IFIELDS],
             ev.strength[CF_IFIELDS], ev.ifields_len, ev.static_in_ifields,
             ev.off[CF_METHODS], ev.strength[CF_METHODS]);
  }
  int verified[CF_COUNT];
  for (int cf = 0; cf < CF_COUNT; cf++) {
    int best_off = -1, best_score = 0;
    for (int off = 0; off < 160; off++)
      if (vote_score[cf][off] > best_score) {
        best_score = vote_score[cf][off];
        best_off = off;
      }
    verified[cf] = vote_strength[cf] >= 2;
    if (best_off >= 0 && vote_strength[cf] >= 1)
      class_field_set(&prof, cf, best_off);
    else if (cf == CF_SFIELDS && vote_strength[cf] == 0)
      prof.class_sfields_off = -1;
  }
  if (dexcache_loader >= 0) prof.dexcache_loader_off = dexcache_loader;
  if (dexcache_location >= 0) prof.dexcache_location_off = dexcache_location;
  if (dexcache_dexfile >= 0) prof.dexcache_dexfile_off = dexcache_dexfile;
  diag_add(&diag, "dexcache", probe_ev.dex != NULL,
           "loader@%d location@%d dexfile@%d dex=%s strings=%u types=%u "
           "fields=%u methods=%u class_defs=%u",
           prof.dexcache_loader_off, prof.dexcache_location_off,
           prof.dexcache_dexfile_off,
           probe_ev.dex ? (probe_ev.dex->is_cdex ? "cdex" : "dex") : "none",
           probe_ev.dex ? probe_ev.dex->string_ids_size : 0,
           probe_ev.dex ? probe_ev.dex->type_ids_size : 0,
           probe_ev.dex ? probe_ev.dex->field_ids_size : 0,
           probe_ev.dex ? probe_ev.dex->method_ids_size : 0,
           probe_ev.dex ? probe_ev.dex->class_defs_size : 0);
  /* ---- DexFile begin/size ---- */
  int dexfile_verified = 0;
  if (probe_ev.dex_cache_addr) {
    uint64_t dexfile = 0;
    rd_ptr64(probe_ev.dex_cache_addr + (uint64_t)prof.dexcache_dexfile_off,
             &dexfile);
    if (dexfile) {
      unsigned char df[80];
      if (read_mem(dexfile, df, sizeof(df)) >= 40) {
        for (int off = 0; off <= 32; off += 8) {
          uint64_t begin = untag(buf_u64(df, off));
          if (begin && probe_ev.dex && begin == probe_ev.dex->begin) {
            prof.dexfile_begin_off = off;
            dexfile_verified = 1;
            break;
          }
        }
        uint32_t want_size = 0;
        if (probe_ev.dex) {
          unsigned char hdr[40];
          if (read_full(probe_ev.dex->begin, hdr, sizeof(hdr)))
            want_size = buf_u32(hdr, 32);
        }
        for (int off = 0; off + 4 <= 80; off += 4) {
          if (want_size && buf_u32(df, off) == want_size) {
            prof.dexfile_size_off = off;
            break;
          }
        }
      }
    }
  }
  diag_add(&diag, "dexfile", dexfile_verified, "begin@%d size@%d",
           prof.dexfile_begin_off, prof.dexfile_size_off);
  /* ---- String layout ---- */
  int string_verified = 0;
  {
    int ascii_len = (int)strlen(PROBE_ASCII);
    int chinese_len = 8; /* "Muse" + 4 CJK chars */
    for (int count_off = 4; count_off <= 32; count_off += 4) {
      uint32_t pa = 0, pc = 0;
      if (!rd_u32(hit.ascii + (uint64_t)count_off, &pa)) continue;
      if (!rd_u32(hit.chinese + (uint64_t)count_off, &pc)) continue;
      int a_ok = (int)(pa >> 1) == ascii_len && (pa & 1) == 0;
      int c_ok = (int)(pc >> 1) == chinese_len && (pc & 1) == 1;
      if (!a_ok || !c_ok) continue;
      int data_off = count_off + 8;
      char raw[64] = {0};
      read_mem(hit.ascii + (uint64_t)data_off, raw, (size_t)ascii_len);
      if (memcmp(raw, PROBE_ASCII, (size_t)ascii_len) != 0) continue;
      prof.string_count_off = count_off;
      prof.string_hash_off = count_off + 4;
      prof.string_data_off = data_off;
      uint32_t hash = 0;
      rd_u32(hit.ascii + (uint64_t)prof.string_hash_off, &hash);
      string_verified = 1;
      diag_add(&diag, "string_layout", 1,
               "count/coder@%d hash@%d (value %d, expected %d or 0) data@%d; "
               "ascii latin1 len=%d, chinese utf16 len=%d",
               count_off, prof.string_hash_off, (int32_t)hash,
               java_string_hash(PROBE_ASCII), data_off, ascii_len, chinese_len);
      break;
    }
    if (!string_verified)
      diag_add(&diag, "string_layout", 0,
               "no count/coder+data slot pair matched both probe strings");
  }
  /* ---- array layout ---- */
  int array_verified = 0;
  int array_len = -1;
  if (hit.array) {
    unsigned char b[256];
    memset(b, 0, sizeof(b));
    ssize_t got = read_mem(hit.array, b, sizeof(b));
    for (int len_off = 8; len_off <= 32 && got > len_off + 4; len_off += 4) {
      int32_t len = (int32_t)buf_u32(b, len_off);
      if (len < 0 || len > 100000) continue;
      int data_off = len_off + 4;
      int good = 0, bad = 0;
      for (int32_t i = 0; i < len && i < 64; i++) {
        if (data_off + i * 4 + 4 > got) break;
        uint64_t e = buf_ref(b, data_off + i * 4);
        if (!e) { good++; continue; }
        char *s = quick_string(e, 256);
        if (s) { good++; free(s); } else bad++;
      }
      if (len > 0 && good > 0 && bad == 0) {
        prof.array_length_off = len_off;
        prof.array_data_off = data_off;
        array_len = len;
        array_verified = 1;
        diag_add(&diag, "array_layout", 1,
                 "length@%d data@%d len=%d element_refs_ok=%d",
                 len_off, data_off, len, good);
        break;
      }
    }
    if (!array_verified)
      diag_add(&diag, "array_layout", 0, "no length/data slot pair validated");
  }
  /* ---- ArtField layout + static storage ---- */
  int artfield_verified = 0;
  int static_magic_off = -1, static_instance_off = -1;
  {
    /* scan probe class object for static storage */
    unsigned char *cb = (unsigned char *)calloc(1, 4096);
    ssize_t got = cb ? read_mem(hit.klass, cb, 4096) : 0;
    if (got > 64) {
      for (int off = 8; off + 8 <= got; off += 4) {
        if (buf_u64(cb, off) == PROBE_STATIC_MAGIC && static_magic_off < 0)
          static_magic_off = off;
        if (buf_ref(cb, off) == hit.instance && static_instance_off < 0)
          static_instance_off = off;
      }
    }
    free(cb);
    /* cross-check ArtField entries against observed field offsets */
    G.prof = prof;
    reset_caches();
    ClassInfo *pci = load_class(hit.klass);
    int matched = 0, total_fields = 0;
    if (pci) {
      load_fields(pci);
      total_fields = pci->nfields;
      for (int i = 0; i < pci->nfields; i++) {
        FieldInfo *f = &pci->fields[i];
        int observed = -1;
        if (strcmp(f->name, "magicA") == 0) observed = hit.magic_a_off;
        else if (strcmp(f->name, "magicB") == 0) observed = hit.magic_b_off;
        else if (strcmp(f->name, "sentinel") == 0) observed = hit.sentinel_off;
        else if (strcmp(f->name, "ascii") == 0) observed = hit.ascii_off;
        else if (strcmp(f->name, "chinese") == 0) observed = hit.chinese_off;
        else if (strcmp(f->name, "className") == 0) observed = hit.class_name_off;
        else if (strcmp(f->name, "array") == 0) observed = hit.array_off;
        else if (strcmp(f->name, "windowManager") == 0) observed = hit.wm_off;
        else if (strcmp(f->name, "windowManagerGlobal") == 0) observed = hit.wmg_off;
        else if (strcmp(f->name, "STATIC_MAGIC") == 0) observed = static_magic_off;
        else if (strcmp(f->name, "instance") == 0) observed = static_instance_off;
        if (observed >= 0 && (int)f->offset == observed) matched++;
      }
    }
    artfield_verified = matched >= 6;
    if (probe_ev.ifields_data_off >= 0)
      prof.artfield_array_data_off = probe_ev.ifields_data_off;
    diag_add(&diag, "artfield_layout", artfield_verified,
             "entry=16B decl@0 access@4 dex_idx@8 offset@12 data@%d; "
             "%d/%d probe fields match observed offsets; statics_in_ifields=%d",
             prof.artfield_array_data_off, matched, total_fields,
             probe_ev.static_in_ifields);
    if (static_magic_off > 0) {
      uint32_t csize = 0;
      if (rd_u32(hit.klass + (uint64_t)prof.class_size_off, &csize) &&
          csize >= 64 && csize <= 4096 &&
          static_magic_off >= (int)csize)
        verified[CF_CLASS_SIZE] = 1;
    }
    diag_add(&diag, "static_fields", static_magic_off >= 0,
             "STATIC_MAGIC at class+%d, instance at class+%d, class_size=%u",
             static_magic_off, static_instance_off, prof.class_size_off >= 0 ?
             (pci ? pci->class_size : 0) : 0);
  }
  /* ---- WindowManagerGlobal static slot + boot image ---- */
  int wmg_verified = 0;
  prof.wmg_class_addr = wmg_class;
  prof.wmg_sdefault_off = -1;
  if (wmg_class && hit.wmg) {
    unsigned char *cb = (unsigned char *)calloc(1, 4096);
    ssize_t got = cb ? read_mem(wmg_class, cb, 4096) : 0;
    if (got > 64) {
      for (int off = 8; off + 4 <= got; off += 4) {
        if (buf_ref(cb, off) == hit.wmg) {
          prof.wmg_sdefault_off = off;
          wmg_verified = 1;
          break;
        }
      }
    }
    free(cb);
    /* confirm via the sDefault ArtField descriptor if present */
    G.prof = prof;
    reset_caches();
    ClassInfo *wci = load_class(wmg_class);
    if (wci) {
      load_fields(wci);
      for (int i = 0; i < wci->nfields; i++) {
        FieldInfo *f = &wci->fields[i];
        if (f->is_static && strcmp(f->name, "sDefault") == 0) {
          if ((int)f->offset == prof.wmg_sdefault_off) wmg_verified = 1;
          else if (prof.wmg_sdefault_off < 0) {
            uint64_t v = 0;
            if (rd_ref(wmg_class + f->offset, &v) && v == hit.wmg) {
              prof.wmg_sdefault_off = (int)f->offset;
              wmg_verified = 1;
            }
          }
        }
      }
    }
  }
  diag_add(&diag, "wmg", wmg_verified,
           "wmg instance=0x%" PRIx64 " class=0x%" PRIx64 " sDefault@%d",
           hit.wmg, wmg_class, prof.wmg_sdefault_off);
  prof.boot_image_base = 0;
  {
    Region *r = string_class ? region_of(string_class) : NULL;
    if (!r && wmg_class) r = region_of(wmg_class);
    if (r && (r->kind == R_BOOTART || r->kind == R_IMAGE))
      prof.boot_image_base = r->start - r->file_off;
    if (!prof.boot_image_base) {
      for (int i = 0; i < G.nreg; i++)
        if (G.regs[i].kind == R_BOOTART) {
          prof.boot_image_base = G.regs[i].start - G.regs[i].file_off;
          break;
        }
    }
  }
  diag_add(&diag, "boot_image", prof.boot_image_base != 0,
           "boot_image_base=0x%" PRIx64, prof.boot_image_base);
  /* ---- readback verification with the derived profile ---- */
  G.prof = prof;
  G.prof_loaded = 1;
  reset_caches();
  int verify_ok = 0;
  {
    ClassInfo *pci = load_class(hit.klass);
    char *ascii = read_string_obj(hit.ascii, 256, NULL);
    char *chinese = read_string_obj(hit.chinese, 256, NULL);
    uint64_t sdefault = 0;
    if (prof.wmg_class_addr && prof.wmg_sdefault_off >= 0)
      rd_ref(prof.wmg_class_addr + (uint64_t)prof.wmg_sdefault_off, &sdefault);
    verify_ok = pci && strcmp(pci->name, PROBE_CLASS_DOTTED) == 0 &&
                ascii && strcmp(ascii, PROBE_ASCII) == 0 &&
                chinese && strcmp(chinese, PROBE_CHINESE) == 0 &&
                (!hit.wmg || sdefault == hit.wmg);
    diag_add(&diag, "verify", verify_ok,
             "probe class=%s ascii=%s chinese_ok=%s sDefault_match=%s",
             pci ? pci->name : "(null)", ascii ? ascii : "(null)",
             (chinese && strcmp(chinese, PROBE_CHINESE) == 0) ? "yes" : "no",
             sdefault == hit.wmg ? "yes" : "no");
    free(ascii); free(chinese);
  }
  int ok = core_ok && string_verified && array_verified &&
           artfield_verified && probe_ev.dex != NULL && verify_ok;
  sb_addf(out, "{\"ok\":%s,\"mode\":\"calibrate\",\"pid\":%d,\"starttime\":%lld",
          ok ? "true" : "false", G.pid, G.starttime);
  sb_add(out, ",\"profile\":");
  profile_emit(out, &prof);
  sb_addf(out, ",\"profile_partial\":%s", ok ? "false" : "true");
  sb_add(out, ",\"verified\":{");
  int first = 1;
  for (int cf = 0; cf < CF_COUNT; cf++) {
    if (!first) sb_add(out, ",");
    first = 0;
    sb_json_str(out, kClassFieldNames[cf]);
    sb_addf(out, ":%s", verified[cf] ? "true" : "false");
  }
  sb_addf(out, ",\"string_layout\":%s,\"array_layout\":%s,"
               "\"artfield_layout\":%s,\"dexcache\":%s,\"dexfile\":%s,"
               "\"wmg_sdefault\":%s,\"boot_image_base\":%s}",
          string_verified ? "true" : "false",
          array_verified ? "true" : "false",
          artfield_verified ? "true" : "false",
          probe_ev.dex ? "true" : "false",
          dexfile_verified ? "true" : "false",
          wmg_verified ? "true" : "false",
          prof.boot_image_base ? "true" : "false");
  sb_add(out, ",\"probe\":{\"instance_ref\":");
  emit_ref(out, hit.instance);
  sb_add(out, ",\"class_ref\":"); emit_ref(out, hit.klass);
  sb_addf(out, ",\"score\":%d,\"field_offsets\":{\"magicA\":%d,\"magicB\":%d,"
               "\"sentinel\":%d,\"ascii\":%d,\"chinese\":%d,\"className\":%d,"
               "\"array\":%d,\"windowManager\":%d,\"windowManagerGlobal\":%d,"
               "\"STATIC_MAGIC\":%d,\"instance\":%d}",
          hit.score, hit.magic_a_off, hit.magic_b_off, hit.sentinel_off,
          hit.ascii_off, hit.chinese_off, hit.class_name_off, hit.array_off,
          hit.wm_off, hit.wmg_off, static_magic_off, static_instance_off);
  sb_add(out, ",\"ascii\":"); sb_json_str(out, PROBE_ASCII);
  sb_add(out, ",\"chinese\":"); sb_json_str(out, PROBE_CHINESE);
  sb_addf(out, ",\"array_length\":%d", array_len);
  if (hit.wm) { sb_add(out, ",\"window_manager_ref\":"); emit_ref(out, hit.wm); }
  if (hit.wmg) { sb_add(out, ",\"window_manager_global_ref\":"); emit_ref(out, hit.wmg); }
  sb_add(out, "},\"diag\":[");
  if (diag.b.s) sb_add(out, diag.b.s);
  sb_addf(out, "],\"elapsed_ms\":%lld,\"read_calls\":%ld,\"read_fails\":%ld}",
          (long long)(now_ms() - G.req_start_ms), G.read_calls, G.read_fails);
  sb_free(&diag.b);
}

/* ------------------------------------------------------------------ */
/* Dispatch / main                                                     */
/* ------------------------------------------------------------------ */
#ifdef MUSE_INSPECT_SELFTEST
static void mode_selftest(JVal *req, StrBuf *out);
#endif
static void dispatch(JVal *req, StrBuf *out, int is_batch_sub);
static int g_batch_pid;
static void mode_batch(JVal *req, StrBuf *out) {
  JVal *reqs = jget(req, "requests");
  if (!reqs || reqs->type != J_ARR) {
    emit_error(out, "batch", "bad_request", "requests array is required");
    return;
  }
  if (reqs->n > 64) {
    emit_error(out, "batch", "bad_request", "batch limited to 64 requests");
    return;
  }
  g_batch_pid = G.pid;
  begin_ok(out, "batch");
  sb_addf(out, ",\"batch_snapshot_id\":\"snap://%d/%lld/%lld\""
               ",\"count\":%d,\"results\":[",
          G.pid, G.starttime, G.req_start_ms, reqs->n);
  int batch_ok = 0, batch_err = 0;
  for (int i = 0; i < reqs->n; i++) {
    if (i) sb_add(out, ",");
    JVal *sub = reqs->items[i];
    if (!sub || sub->type != J_OBJ) {
      sb_add(out, "{\"ok\":false,\"mode\":null,\"error\":{\"code\":\"bad_request\","
                  "\"message\":\"batch item must be an object\"}}");
      batch_err++;
      continue;
    }
    /* inherit pid/profile/timeout from the batch envelope */
    if (!jget(sub, "pid") && jget(req, "pid")) {
      /* shallow-copy by temporarily linking: dispatch reads pid/profile
       * from the sub-request, falling back to globals already set from
       * the envelope, so nothing to copy here. */
    }
    StrBuf sub_out;
    sb_init(&sub_out, G.max_output);
    dispatch(sub, &sub_out, 1);
    if (sub_out.s && strstr(sub_out.s, "\"ok\":true") == sub_out.s + 1)
      batch_ok++;
    else
      batch_err++;
    if (sub_out.s) sb_add(out, sub_out.s);
    sb_free(&sub_out);
    if (deadline_exceeded() && i + 1 < reqs->n) {
      for (int j = i + 1; j < reqs->n; j++) {
        sb_add(out, ",{\"ok\":false,\"error\":{\"code\":\"deadline\","
                    "\"message\":\"batch deadline exceeded\"}}");
        batch_err++;
      }
      break;
    }
  }
  sb_addf(out, "],\"consistency\":{\"atomic\":false"
               ",\"same_process\":true,\"pid\":%d,\"starttime\":%lld"
               ",\"subresult_count\":%d,\"ok_count\":%d"
               ",\"error_count\":%d,\"partial\":%s"
               ",\"consistent\":true}",
          G.pid, G.starttime, reqs->n, batch_ok, batch_err,
          (batch_ok > 0 && batch_err > 0) ? "true" : "false");
  end_ok(out);
}
static int mode_is_scan(const char *mode) {
  return strcmp(mode, "calibrate") == 0 || strcmp(mode, "find_instances") == 0 ||
         strcmp(mode, "strsearch") == 0 || strcmp(mode, "whorefs") == 0;
}
static void dispatch(JVal *req, StrBuf *out, int is_batch_sub) {
  const char *mode = jstr(req, "mode");
  if (!mode) mode = jstr(req, "action");
  if (!mode || !*mode) {
    emit_error(out, "", "bad_request", "mode is required");
    return;
  }
#ifdef MUSE_INSPECT_SELFTEST
  if (strcmp(mode, "_selftest") == 0) { mode_selftest(req, out); return; }
#endif
  /* pid / starttime binding */
  long long pid_req = jll(req, "pid", -1);
  if (is_batch_sub && pid_req > 0 && g_batch_pid > 0 &&
      pid_req != g_batch_pid) {
    emit_error(out, mode, "bad_request",
               "batch requests must share the envelope pid");
    return;
  }
  if (!is_batch_sub || pid_req > 0) {
    if (pid_req <= 0) {
      emit_error(out, mode, "bad_request", "pid is required");
      return;
    }
    if ((int)pid_req != G.pid) {
      G.pid = (int)pid_req;
      reset_caches();
      regions_clear();
      if (G.mem_fd >= 0) { close(G.mem_fd); G.mem_fd = -1; }
      if (G.pagemap_fd >= 0) { close(G.pagemap_fd); G.pagemap_fd = -1; }
    }
  }
  if (G.pid <= 0) {
    emit_error(out, mode, "bad_request", "pid is required");
    return;
  }
  long long st = load_starttime(G.pid);
  if (st < 0) {
    char msg[128];
    snprintf(msg, sizeof(msg), "process %d not found or not readable", G.pid);
    G.starttime = 0;
    emit_error(out, mode, "no_such_process", msg);
    return;
  }
  if (st != G.starttime) {
    G.starttime = st;
    reset_caches();
    regions_clear();
  }
  long long want_st = jll(req, "starttime", -1);
  if (want_st >= 0 && want_st != G.starttime) {
    char msg[192];
    snprintf(msg, sizeof(msg),
             "starttime mismatch: request %lld, process %lld (pid reused?)",
             want_st, G.starttime);
    emit_error(out, mode, "stale_process", msg);
    return;
  }
  if (!G.nreg) {
    if (!load_maps()) {
      emit_error(out, mode, "maps_unreadable",
                 "cannot read /proc/<pid>/maps (root required?)");
      return;
    }
    reader_open();
  }
  /* profile: required for every mode except calibrate/batch envelope */
  JVal *profile = jget(req, "profile");
  if (profile && profile->type == J_OBJ) {
    Profile p;
    profile_defaults(&p);
    profile_load(&p, profile);
    G.prof = p;
    G.prof_loaded = 1;
    reset_caches();
  }
  int is_calibrate = strcmp(mode, "calibrate") == 0;
  int is_batch = strcmp(mode, "batch") == 0;
  if (!is_calibrate && !is_batch && !G.prof_loaded) {
    emit_error(out, mode, "profile_required",
               "profile from calibrate is required for this mode");
    return;
  }
  /* deadline + output cap (batch sub-requests share the envelope
   * deadline unless they carry their own timeout) */
  long long timeout = jll(req, "timeout_ms", -1);
  if (timeout < 0) timeout = jll(req, "deadline_ms", -1);
  if (!is_batch_sub || timeout > 0) {
    if (timeout < 0) timeout = mode_is_scan(mode) || is_batch ? 10000 : 5000;
    timeout = clampl(timeout, 100, 60000);
    G.deadline_ms = now_ms() + timeout;
  }
  long long max_out = jll(req, "max_output_bytes", -1);
  if (!is_batch_sub || max_out > 0) {
    if (max_out < 0) max_out = 2 * 1024 * 1024;
    G.max_output = (size_t)clampl(max_out, 16384, 16 * 1024 * 1024);
    if (out->limit == 0 || !is_batch_sub) out->limit = G.max_output;
  }
  if (is_batch) {
    if (!is_batch_sub) mode_batch(req, out);
    else emit_error(out, mode, "bad_request", "nested batch not supported");
    return;
  }
  if (is_calibrate) mode_calibrate(req, out);
  else if (strcmp(mode, "view_tree") == 0) mode_view_tree(req, out);
  else if (strcmp(mode, "roots") == 0) mode_roots(req, out);
  else if (strcmp(mode, "extract_list") == 0) mode_extract_list(req, out);
  else if (strcmp(mode, "inspect_object") == 0) mode_inspect_object(req, out);
  else if (strcmp(mode, "compose_walk") == 0) mode_compose_walk(req, out);
  else if (strcmp(mode, "find_instances") == 0) mode_find_instances(req, out);
  else if (strcmp(mode, "strsearch") == 0) mode_strsearch(req, out);
  else if (strcmp(mode, "whorefs") == 0) mode_whorefs(req, out, 0);
  else {
    char msg[256];
    snprintf(msg, sizeof(msg),
             "unknown mode '%s' (calibrate|view_tree|roots|extract_list|"
             "inspect_object|compose_walk|find_instances|strsearch|whorefs|batch)", mode);
    emit_error(out, mode, "unknown_mode", msg);
  }
}
int main(int argc, char **argv) {
  (void)argc; (void)argv;
  memset(&G, 0, sizeof(G));
  G.mem_fd = -1; G.pagemap_fd = -1;
  G.req_start_ms = now_ms();
  G.deadline_ms = G.req_start_ms + 10000;
  G.max_output = 2 * 1024 * 1024;
  profile_defaults(&G.prof);
  /* read all of stdin (bounded) */
  size_t cap = 65536, len = 0;
  char *input = (char *)malloc(cap);
  if (!input) return 1;
  for (;;) {
    if (len + 8192 + 1 > cap) {
      cap *= 2;
      if (cap > (8u << 20)) break;
      char *ni = (char *)realloc(input, cap);
      if (!ni) break;
      input = ni;
    }
    ssize_t r = read(STDIN_FILENO, input + len, cap - len - 1);
    if (r < 0) { if (errno == EINTR) continue; break; }
    if (r == 0) break;
    len += (size_t)r;
  }
  input[len] = 0;
  StrBuf out;
  sb_init(&out, G.max_output);
  JVal *req = len ? jparse(input, len) : NULL;
  if (!req || req->type != J_OBJ) {
    emit_error(&out, "", "bad_json",
               "stdin must contain one JSON object request");
  } else {
    dispatch(req, &out, 0);
  }
  if (out.s) {
    fwrite(out.s, 1, out.len, stdout);
    fputc('\n', stdout);
  }
  jfree(req);
  free(input);
  sb_free(&out);
  return 0;
}

/* ------------------------------------------------------------------ */
/* Offline synthetic-heap self test (compile-time only, host use).     */
/* Builds a miniature ART heap + dex in a MAP_32BIT region so that     */
/* compressed 32-bit refs work, then drives the real mode handlers.    */
/* Production builds do not define MUSE_INSPECT_SELFTEST.              */
/* ------------------------------------------------------------------ */
#ifdef MUSE_INSPECT_SELFTEST
typedef struct { const char *name, *type; int offset, access, dex_idx; } StField;
typedef struct {
  const char *desc, *super_desc;
  int obj_size, access, nfields;
  StField fields[16];
  uint64_t addr, component_addr, loader_addr;
} StClass;
static StClass st_classes[64];
static int st_nclasses;
static unsigned char *st_mem;
static uint64_t st_base;
static size_t st_cursor, st_size;
static uint64_t st_alloc(size_t n) {
  st_cursor = (st_cursor + 7) & ~(size_t)7;
  uint64_t a = st_base + st_cursor;
  st_cursor += (n + 7) & ~(size_t)7;
  return a;
}
static void st_w32(uint64_t a, uint32_t v) { memcpy(st_mem + (a - st_base), &v, 4); }
static void st_w64(uint64_t a, uint64_t v) { memcpy(st_mem + (a - st_base), &v, 8); }
static void st_wref(uint64_t a, uint64_t v) { st_w32(a, (uint32_t)v); }
static int st_add_class(const char *desc, const char *super, int obj_size,
                        int access) {
  StClass *c = &st_classes[st_nclasses];
  memset(c, 0, sizeof(*c));
  c->desc = desc; c->super_desc = super; c->obj_size = obj_size;
  c->access = access;
  return st_nclasses++;
}
static void st_add_field(int ci, const char *name, const char *type,
                         int offset, int access) {
  StClass *c = &st_classes[ci];
  StField *f = &c->fields[c->nfields++];
  f->name = name; f->type = type; f->offset = offset; f->access = access;
  f->dex_idx = -1;
}
static int st_class_by_desc(const char *desc) {
  for (int i = 0; i < st_nclasses; i++)
    if (strcmp(st_classes[i].desc, desc) == 0) return i;
  return -1;
}
/* tiny dex builder */
static const char *st_strings[1024]; static int st_nstrings;
static const char *st_types[512]; static int st_ntypes;
static struct { const char *cls, *type, *name; } st_dexfields[512];
static int st_ndexfields;
static struct { const char *cls, *name; } st_dexmethods[256];
static int st_ndexmethods;
static const char *st_classdefs[128]; static int st_nclassdefs;
static int st_str_idx(const char *s) {
  for (int i = 0; i < st_nstrings; i++)
    if (strcmp(st_strings[i], s) == 0) return i;
  st_strings[st_nstrings] = s;
  return st_nstrings++;
}
static int st_type_idx(const char *desc) {
  for (int i = 0; i < st_ntypes; i++)
    if (strcmp(st_types[i], desc) == 0) return i;
  st_str_idx(desc);
  st_types[st_ntypes] = desc;
  return st_ntypes++;
}
static uint64_t st_build_dex(uint32_t *size_out) {
  for (int i = 0; i < st_nclasses; i++) {
    st_type_idx(st_classes[i].desc);
    if (st_classes[i].desc[0] != '[')
      st_classdefs[st_nclassdefs++] = st_classes[i].desc;
    for (int j = 0; j < st_classes[i].nfields; j++) {
      StField *f = &st_classes[i].fields[j];
      st_type_idx(f->type);
      st_str_idx(f->name);
      f->dex_idx = st_ndexfields;
      st_dexfields[st_ndexfields].cls = st_classes[i].desc;
      st_dexfields[st_ndexfields].type = f->type;
      st_dexfields[st_ndexfields].name = f->name;
      st_ndexfields++;
    }
    if (st_classes[i].desc[0] != '[') {
      st_str_idx("<init>");
      st_dexmethods[st_ndexmethods].cls = st_classes[i].desc;
      st_dexmethods[st_ndexmethods].name = "<init>";
      st_ndexmethods++;
    }
  }
  uint32_t header = 112;
  uint32_t sids_off = header;
  uint32_t tids_off = sids_off + (uint32_t)st_nstrings * 4;
  uint32_t fids_off = tids_off + (uint32_t)st_ntypes * 4;
  uint32_t mids_off = fids_off + (uint32_t)st_ndexfields * 8;
  uint32_t defs_off = mids_off + (uint32_t)st_ndexmethods * 8;
  uint32_t data_off = defs_off + (uint32_t)st_nclassdefs * 32;
  uint32_t string_data_off[1024];
  uint32_t cur = data_off;
  for (int i = 0; i < st_nstrings; i++) {
    string_data_off[i] = cur;
    cur += 1 + (uint32_t)strlen(st_strings[i]) + 1;
  }
  uint32_t file_size = cur;
  uint64_t dex = st_alloc(file_size);
  unsigned char *d = st_mem + (dex - st_base);
  memset(d, 0, file_size);
  memcpy(d, "dex\n035", 8);
  #define ST_DW(off, v) do { uint32_t _v = (v); memcpy(d + (off), &_v, 4); } while (0)
  ST_DW(32, file_size); ST_DW(36, header); ST_DW(40, 0x12345678u);
  ST_DW(56, (uint32_t)st_nstrings); ST_DW(60, sids_off);
  ST_DW(64, (uint32_t)st_ntypes); ST_DW(68, tids_off);
  ST_DW(72, 0); ST_DW(76, 0);
  ST_DW(80, (uint32_t)st_ndexfields); ST_DW(84, fids_off);
  ST_DW(88, (uint32_t)st_ndexmethods); ST_DW(92, mids_off);
  ST_DW(96, (uint32_t)st_nclassdefs); ST_DW(100, defs_off);
  for (int i = 0; i < st_nstrings; i++) {
    ST_DW(sids_off + (uint32_t)i * 4, string_data_off[i]);
    unsigned char *sd = d + string_data_off[i];
    size_t len = strlen(st_strings[i]);
    sd[0] = (unsigned char)len; /* uleb128, all test strings < 128 */
    memcpy(sd + 1, st_strings[i], len + 1);
  }
  for (int i = 0; i < st_ntypes; i++)
    ST_DW(tids_off + (uint32_t)i * 4, (uint32_t)st_str_idx(st_types[i]));
  for (int i = 0; i < st_ndexfields; i++) {
    unsigned char *e = d + fids_off + (uint32_t)i * 8;
    uint16_t ci = (uint16_t)st_type_idx(st_dexfields[i].cls);
    uint16_t ti = (uint16_t)st_type_idx(st_dexfields[i].type);
    memcpy(e, &ci, 2); memcpy(e + 2, &ti, 2);
    uint32_t ni = (uint32_t)st_str_idx(st_dexfields[i].name);
    memcpy(e + 4, &ni, 4);
  }
  for (int i = 0; i < st_ndexmethods; i++) {
    unsigned char *e = d + mids_off + (uint32_t)i * 8;
    uint16_t ci = (uint16_t)st_type_idx(st_dexmethods[i].cls);
    memcpy(e, &ci, 2);
    uint32_t ni = (uint32_t)st_str_idx(st_dexmethods[i].name);
    memcpy(e + 4, &ni, 4);
  }
  for (int i = 0; i < st_nclassdefs; i++) {
    unsigned char *e = d + defs_off + (uint32_t)i * 32;
    uint32_t ci = (uint32_t)st_type_idx(st_classdefs[i]);
    int cls = st_class_by_desc(st_classdefs[i]);
    uint32_t super = 0xffffffffu;
    if (cls >= 0 && st_classes[cls].super_desc)
      super = (uint32_t)st_type_idx(st_classes[cls].super_desc);
    memcpy(e, &ci, 4);
    uint32_t acc = 1; memcpy(e + 4, &acc, 4);
    memcpy(e + 8, &super, 4);
    uint32_t noff = 0xffffffffu;
    memcpy(e + 16, &noff, 4);
  }
  #undef ST_DW
  *size_out = file_size;
  return dex;
}
static uint64_t st_string_class_addr;
static uint64_t st_make_string(const char *utf8) {
  /* decode utf8 to code points */
  uint32_t cps[512]; int n = 0;
  const unsigned char *p = (const unsigned char *)utf8;
  int non_ascii = 0;
  while (*p && n < 512) {
    uint32_t cp;
    if (*p < 0x80) { cp = *p; p++; }
    else if ((*p & 0xe0) == 0xc0) { cp = ((*p & 0x1f) << 6) | (p[1] & 0x3f); p += 2; }
    else if ((*p & 0xf0) == 0xe0) {
      cp = ((*p & 0x0f) << 12) | ((p[1] & 0x3f) << 6) | (p[2] & 0x3f); p += 3;
    } else { cp = 0xfffd; p++; }
    if (cp >= 0x80) non_ascii = 1;
    cps[n++] = cp;
  }
  int coder = non_ascii ? 1 : 0;
  uint64_t a = st_alloc(16 + (size_t)n * 2 + 8);
  st_wref(a, st_string_class_addr);
  st_w32(a + 8, ((uint32_t)n << 1) | (uint32_t)coder);
  st_w32(a + 12, (uint32_t)java_string_hash(utf8));
  unsigned char *data = st_mem + (a - st_base) + 16;
  if (coder == 0) {
    for (int i = 0; i < n; i++) data[i] = (unsigned char)cps[i];
  } else {
    for (int i = 0; i < n; i++) {
      uint16_t u = (uint16_t)cps[i];
      memcpy(data + i * 2, &u, 2);
    }
  }
  return a;
}
static uint64_t st_make_array(uint64_t array_class, const uint64_t *elems, int n) {
  uint64_t a = st_alloc(12 + (size_t)(n > 0 ? n : 0) * 4 + 4);
  st_wref(a, array_class);
  st_w32(a + 8, (uint32_t)n);
  for (int i = 0; i < n; i++) st_wref(a + 12 + (uint64_t)i * 4, elems ? elems[i] : 0);
  return a;
}
static uint64_t st_make_obj(int class_idx, int size) {
  uint64_t a = st_alloc((size_t)size);
  st_wref(a, st_classes[class_idx].addr);
  return a;
}
/* ---- compose_walk synthetic fixture helpers (v2.0) ---- */
/* Field offsets match the compose classes registered in
 * mode_selftest: LayoutNode semanticsId@8 _zSortedChildren@16
 * _semanticsConfiguration@28 lastSize@32 lastOffsetFromParent@40
 * layoutDelegate@48; SemanticsConfiguration merge@8 clear@12
 * props@16; MutableScatterMap keys@8 values@12 _size@16;
 * SemanticsPropertyKey name@8 isImportant@12; MutableVector
 * content@8 size@12; SingletonList element@8; AnnotatedString
 * text@8. */
static uint64_t st_cw_singleton(int singleton_cls, uint64_t elem) {
  uint64_t a = st_make_obj(singleton_cls, 16);
  st_wref(a + 8, elem);
  return a;
}
static uint64_t st_cw_annotated(int annotated_cls, const char *text) {
  uint64_t a = st_make_obj(annotated_cls, 16);
  st_wref(a + 8, st_make_string(text));
  return a;
}
static uint64_t st_cw_semcfg(int cfg_cls, int scatter_cls, int key_cls,
                             uint64_t obj_arr_cls, int merge,
                             const char *const *names,
                             const uint64_t *vals, int n) {
  uint64_t keys[20], values[20];
  keys[0] = 0; /* scatter-map empty slot */
  values[0] = 0;
  for (int i = 0; i < n; i++) {
    uint64_t key = st_make_obj(key_cls, 24);
    st_wref(key + 8, st_make_string(names[i]));
    st_w32(key + 12, 1);
    keys[i + 1] = key;
    values[i + 1] = vals[i];
  }
  uint64_t scatter = st_make_obj(scatter_cls, 24);
  st_wref(scatter + 8, st_make_array(obj_arr_cls, keys, n + 1));
  st_wref(scatter + 12, st_make_array(obj_arr_cls, values, n + 1));
  st_w32(scatter + 16, (uint32_t)n);
  uint64_t cfg = st_make_obj(cfg_cls, 24);
  st_w32(cfg + 8, merge ? 1 : 0);
  st_w32(cfg + 12, 0);
  st_wref(cfg + 16, scatter);
  return cfg;
}
static uint64_t st_cw_packed(int hi, int lo) {
  return ((uint64_t)(uint32_t)hi << 32) | (uint32_t)lo;
}
static uint64_t st_cw_layout(int layout_cls, int vec_cls,
                             uint64_t obj_arr_cls, int sem_id,
                             uint64_t cfg, const uint64_t *children,
                             int nchildren, int size_w, int size_h,
                             int off_x, int off_y) {
  uint64_t a = st_make_obj(layout_cls, 64);
  st_w32(a + 8, (uint32_t)sem_id);
  if (nchildren > 0) {
    uint64_t vec = st_make_obj(vec_cls, 16);
    st_wref(vec + 8, st_make_array(obj_arr_cls, children, nchildren));
    st_w32(vec + 12, (uint32_t)nchildren);
    st_wref(a + 16, vec);
  }
  st_wref(a + 28, cfg);
  st_w64(a + 32, st_cw_packed(size_w, size_h));
  st_w64(a + 40, st_cw_packed(off_x, off_y));
  return a;
}
static int st_checks_passed, st_checks_failed;
static StrBuf st_check_buf;
static int st_check_first;
static void st_check(const char *name, int ok, const char *detail) {
  if (ok) st_checks_passed++; else st_checks_failed++;
  if (!st_check_first) sb_add(&st_check_buf, ",");
  st_check_first = 0;
  sb_add(&st_check_buf, "{\"name\":"); sb_json_str(&st_check_buf, name);
  sb_addf(&st_check_buf, ",\"ok\":%s,\"detail\":", ok ? "true" : "false");
  sb_json_str(&st_check_buf, detail ? detail : "");
  sb_add(&st_check_buf, "}");
}
static char *st_run(const char *json) {
  JVal *req = jparse(json, strlen(json));
  StrBuf out;
  sb_init(&out, 4 * 1024 * 1024);
  if (req) dispatch(req, &out, 0);
  jfree(req);
  if (getenv("ST_DEBUG") && out.s)
    fprintf(stderr, "REQ %s\nRESP %.2000s\n---\n", json, out.s);
  return out.s;
}
static void mode_selftest(JVal *req, StrBuf *out) {
  (void)req;
  st_checks_passed = st_checks_failed = 0;
  sb_init(&st_check_buf, 262144);
  st_check_first = 1;
#ifndef MAP_32BIT
  st_check("map_32bit_available", 0, "MAP_32BIT not defined on this platform");
  sb_add(out, "{\"ok\":false,\"mode\":\"_selftest\",\"checks\":[");
  if (st_check_buf.s) sb_add(out, st_check_buf.s);
  sb_add(out, "]}");
  sb_free(&st_check_buf);
  return;
#else
  st_size = 8 * 1024 * 1024;
  void *mem = mmap(NULL, st_size, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_32BIT, -1, 0);
  if (mem == MAP_FAILED) {
    st_check("mmap_32bit", 0, "mmap MAP_32BIT failed");
    sb_add(out, "{\"ok\":false,\"mode\":\"_selftest\",\"checks\":[");
    if (st_check_buf.s) sb_add(out, st_check_buf.s);
    sb_add(out, "]}");
    sb_free(&st_check_buf);
    return;
  }
  st_mem = (unsigned char *)mem;
  st_base = (uint64_t)(uintptr_t)mem;
  st_cursor = 0x10000;
  memset(st_classes, 0, sizeof(st_classes));
  st_nclasses = st_nstrings = st_ntypes = st_ndexfields = 0;
  st_ndexmethods = st_nclassdefs = 0;
  /* ---- class table ---- */
  int c_object = st_add_class("Ljava/lang/Object;", NULL, 8, 1);
  int c_class = st_add_class("Ljava/lang/Class;", "Ljava/lang/Object;", 112, 0x11);
  int c_string = st_add_class("Ljava/lang/String;", "Ljava/lang/Object;", 32, 0x11);
  st_add_field(c_string, "hashCode", "I", 12, 2);
  int c_string_arr = st_add_class("[Ljava/lang/String;", "Ljava/lang/Object;", 12, 0x11);
  int c_object_arr = st_add_class("[Ljava/lang/Object;", "Ljava/lang/Object;", 12, 0x11);
  int c_charseq = st_add_class("Ljava/lang/CharSequence;", "Ljava/lang/Object;", 8, 0x601);
  int c_number = st_add_class("Ljava/lang/Number;", "Ljava/lang/Object;", 8, 0x401);
  int c_integer = st_add_class("Ljava/lang/Integer;", "Ljava/lang/Number;", 16, 0x11);
  st_add_field(c_integer, "value", "I", 8, 0x12);
  int c_loader = st_add_class("Ljava/lang/ClassLoader;", "Ljava/lang/Object;", 16, 0x401);
  int c_probe = st_add_class(PROBE_CLASS_DESC, "Ljava/lang/Object;", 56, 1);
  st_add_field(c_probe, "ascii", "Ljava/lang/String;", 8, 1);
  st_add_field(c_probe, "chinese", "Ljava/lang/String;", 12, 1);
  st_add_field(c_probe, "className", "Ljava/lang/String;", 16, 1);
  st_add_field(c_probe, "array", "[Ljava/lang/String;", 20, 1);
  st_add_field(c_probe, "windowManager", "Ljava/lang/Object;", 24, 1);
  st_add_field(c_probe, "windowManagerGlobal", "Ljava/lang/Object;", 28, 1);
  st_add_field(c_probe, "sentinel", "I", 32, 1);
  st_add_field(c_probe, "magicA", "J", 40, 1);
  st_add_field(c_probe, "magicB", "J", 48, 1);
  st_add_field(c_probe, "STATIC_MAGIC", "J", 112, 0x19);
  st_add_field(c_probe, "instance", PROBE_CLASS_DESC, 120, 0x9);
  int c_arraylist = st_add_class("Ljava/util/ArrayList;", "Ljava/lang/Object;", 16, 1);
  st_add_field(c_arraylist, "elementData", "[Ljava/lang/Object;", 8, 2);
  st_add_field(c_arraylist, "size", "I", 12, 2);
  int c_wmg = st_add_class("Landroid/view/WindowManagerGlobal;",
                           "Ljava/lang/Object;", 32, 0x11);
  st_add_field(c_wmg, "mRoots", "Ljava/util/ArrayList;", 8, 2);
  st_add_field(c_wmg, "mViews", "Ljava/util/ArrayList;", 12, 2);
  st_add_field(c_wmg, "mParams", "Ljava/util/ArrayList;", 16, 2);
  st_add_field(c_wmg, "mWindowlessRoots", "Ljava/util/ArrayList;", 20, 2);
  st_add_field(c_wmg, "sDefault", "Landroid/view/WindowManagerGlobal;", 112, 0xa);
  int c_wm = st_add_class("Landroid/view/WindowManagerImpl;",
                          "Ljava/lang/Object;", 16, 1);
  st_add_field(c_wm, "mGlobal", "Landroid/view/WindowManagerGlobal;", 8, 2);
  int c_view = st_add_class("Landroid/view/View;", "Ljava/lang/Object;", 64, 1);
  st_add_field(c_view, "mLeft", "I", 8, 4);
  st_add_field(c_view, "mTop", "I", 12, 4);
  st_add_field(c_view, "mRight", "I", 16, 4);
  st_add_field(c_view, "mBottom", "I", 20, 4);
  st_add_field(c_view, "mScrollX", "I", 24, 4);
  st_add_field(c_view, "mScrollY", "I", 28, 4);
  st_add_field(c_view, "mID", "I", 32, 4);
  st_add_field(c_view, "mViewFlags", "I", 36, 4);
  st_add_field(c_view, "mContentDescription", "Ljava/lang/CharSequence;", 40, 2);
  st_add_field(c_view, "mListenerInfo", "Ljava/lang/Object;", 44, 2);
  st_add_field(c_view, "mParent", "Landroid/view/View;", 48, 4);
  st_add_field(c_view, "mTag", "Ljava/lang/Object;", 52, 2);
  st_add_field(c_view, "mAttachInfo",
               "Landroid/view/View$AttachInfo;", 56, 2);
  int c_viewgroup = st_add_class("Landroid/view/ViewGroup;",
                                 "Landroid/view/View;", 72, 1);
  st_add_field(c_viewgroup, "mChildren", "[Landroid/view/View;", 64, 2);
  st_add_field(c_viewgroup, "mChildrenCount", "I", 68, 2);
  int c_textview = st_add_class("Landroid/widget/TextView;",
                                "Landroid/view/View;", 72, 1);
  st_add_field(c_textview, "mText", "Ljava/lang/CharSequence;", 64, 4);
  st_add_field(c_textview, "mInputType", "I", 68, 2);
  int c_recycler = st_add_class("Landroidx/recyclerview/widget/RecyclerView;",
                                "Landroid/view/ViewGroup;", 80, 1);
  st_add_field(c_recycler, "mAdapter", "Ljava/lang/Object;", 72, 2);
  int c_differ = st_add_class("Landroidx/recyclerview/widget/AsyncListDiffer;",
                              "Ljava/lang/Object;", 16, 1);
  st_add_field(c_differ, "mList", "Ljava/util/List;", 8, 2);
  st_add_field(c_differ, "mReadOnlyList", "Ljava/util/List;", 12, 2);
  int c_adapter = st_add_class("Lcom/example/MyAdapter;", "Ljava/lang/Object;", 24, 1);
  st_add_field(c_adapter, "mData", "Ljava/util/ArrayList;", 8, 2);
  st_add_field(c_adapter, "mDiffer",
               "Landroidx/recyclerview/widget/AsyncListDiffer;", 12, 2);
  st_add_field(c_adapter, "mItemCount", "I", 16, 2);
  int c_item = st_add_class("Lcom/example/Item;", "Ljava/lang/Object;", 24, 1);
  st_add_field(c_item, "title", "Ljava/lang/String;", 8, 1);
  st_add_field(c_item, "count", "I", 12, 1);
  st_add_field(c_item, "password", "Ljava/lang/String;", 16, 1);
  int c_root = st_add_class("Landroid/view/ViewRootImpl;",
                            "Ljava/lang/Object;", 48, 1);
  st_add_field(c_root, "mView", "Landroid/view/View;", 8, 4);
  st_add_field(c_root, "mDisplayId", "I", 12, 2);
  st_add_field(c_root, "mWindowAttributes",
               "Landroid/view/WindowManager$LayoutParams;", 16, 4);
  st_add_field(c_root, "mDisplay", "Landroid/view/Display;", 20, 2);
  st_add_field(c_root, "mAdded", "Z", 24, 2);
  st_add_field(c_root, "mWidth", "I", 28, 2);
  st_add_field(c_root, "mHeight", "I", 32, 2);
  st_add_field(c_root, "mTitle", "Ljava/lang/CharSequence;", 36, 2);
  st_add_field(c_root, "mAttachInfo",
               "Landroid/view/View$AttachInfo;", 40, 2);
  int c_attrs = st_add_class("Landroid/view/WindowManager$LayoutParams;",
                             "Ljava/lang/Object;", 32, 1);
  st_add_field(c_attrs, "type", "I", 8, 1);
  st_add_field(c_attrs, "flags", "I", 12, 1);
  st_add_field(c_attrs, "format", "I", 16, 1);
  st_add_field(c_attrs, "width", "I", 20, 1);
  st_add_field(c_attrs, "height", "I", 24, 1);
  st_add_field(c_attrs, "title", "Ljava/lang/CharSequence;", 28, 1);
  int c_display = st_add_class("Landroid/view/Display;",
                               "Ljava/lang/Object;", 16, 1);
  st_add_field(c_display, "mDisplayId", "I", 8, 2);
  int c_attach = st_add_class("Landroid/view/View$AttachInfo;",
                              "Ljava/lang/Object;", 24, 1);
  st_add_field(c_attach, "mDisplay", "Landroid/view/Display;", 8, 1);
  st_add_field(c_attach, "mRootView", "Landroid/view/View;", 12, 1);
  st_add_field(c_attach, "mViewRootImpl",
               "Landroid/view/ViewRootImpl;", 16, 1);
  int c_decor = st_add_class("Lcom/android/internal/policy/DecorView;",
                             "Landroid/view/ViewGroup;", 72, 1);
  int c_rootslist = st_add_class("Lcom/example/RootsList;",
                                 "Ljava/util/ArrayList;", 24, 1);
  st_add_field(c_rootslist, "delegate", "Ljava/util/ArrayList;", 16, 2);
  st_add_field(c_rootslist, "extra", "Ljava/lang/Object;", 20, 2);
  int c_arraymap = st_add_class("Landroid/util/ArrayMap;",
                                "Ljava/lang/Object;", 16, 1);
  st_add_field(c_arraymap, "mArray", "[Ljava/lang/Object;", 8, 2);
  st_add_field(c_arraymap, "mSize", "I", 12, 2);
  int c_at = st_add_class("Landroid/app/ActivityThread;",
                          "Ljava/lang/Object;", 16, 1);
  st_add_field(c_at, "mActivities", "Landroid/util/ArrayMap;", 8, 2);
  int c_record = st_add_class(
      "Landroid/app/ActivityThread$ActivityClientRecord;",
      "Ljava/lang/Object;", 16, 1);
  st_add_field(c_record, "activity", "Landroid/app/Activity;", 8, 1);
  st_add_field(c_record, "window", "Landroid/view/Window;", 12, 1);
  int c_activity = st_add_class("Landroid/app/Activity;",
                                "Ljava/lang/Object;", 16, 1);
  st_add_field(c_activity, "mWindow", "Landroid/view/Window;", 8, 2);
  int c_window = st_add_class("Landroid/view/Window;",
                              "Ljava/lang/Object;", 16, 0x401);
  st_add_field(c_window, "mDecor", "Landroid/view/View;", 8, 2);
  st_add_field(c_window, "mWindowAttributes",
               "Landroid/view/WindowManager$LayoutParams;", 12, 2);
  int c_phone = st_add_class("Lcom/android/internal/policy/PhoneWindow;",
                             "Landroid/view/Window;", 16, 1);
  /* ---- Compose classes (v2.0 compose_walk fixture) ---- */
  int c_acv = st_add_class(
      "Landroidx/compose/ui/platform/AndroidComposeView;",
      "Landroid/view/ViewGroup;", 88, 1);
  st_add_field(c_acv, "root", "Landroidx/compose/ui/node/LayoutNode;", 72, 2);
  st_add_field(c_acv, "semanticsOwner",
               "Landroidx/compose/ui/semantics/SemanticsOwner;", 76, 2);
  st_add_field(c_acv, "a", "Ljava/lang/Object;", 80, 2);
  st_add_field(c_acv, "b", "Ljava/lang/Object;", 84, 2);
  int c_layout = st_add_class("Landroidx/compose/ui/node/LayoutNode;",
                              "Ljava/lang/Object;", 64, 1);
  st_add_field(c_layout, "semanticsId", "I", 8, 2);
  st_add_field(c_layout, "depth", "I", 12, 2);
  st_add_field(c_layout, "_zSortedChildren",
               "Landroidx/compose/runtime/collection/MutableVector;", 16, 2);
  st_add_field(c_layout, "_foldedChildren",
               "Landroidx/compose/runtime/collection/MutableVector;", 20, 2);
  st_add_field(c_layout, "_unfoldedChildren",
               "Landroidx/compose/runtime/collection/MutableVector;", 24, 2);
  st_add_field(c_layout, "_semanticsConfiguration",
               "Landroidx/compose/ui/semantics/SemanticsConfiguration;",
               28, 2);
  st_add_field(c_layout, "lastSize", "J", 32, 2);
  st_add_field(c_layout, "lastOffsetFromParent", "J", 40, 2);
  st_add_field(c_layout, "layoutDelegate",
               "Landroidx/compose/ui/node/LayoutNodeLayoutDelegate;", 48, 2);
  st_add_field(c_layout, "nodes", "Ljava/lang/Object;", 52, 2);
  st_add_field(c_layout, "isVirtual", "Z", 56, 2);
  st_add_field(c_layout, "isDeactivated", "Z", 60, 2);
  int c_semowner = st_add_class(
      "Landroidx/compose/ui/semantics/SemanticsOwner;",
      "Ljava/lang/Object;", 24, 1);
  st_add_field(c_semowner, "listeners", "Ljava/lang/Object;", 8, 2);
  st_add_field(c_semowner, "nodes", "Ljava/lang/Object;", 12, 2);
  st_add_field(c_semowner, "outerSemanticsNode", "Ljava/lang/Object;", 16, 2);
  st_add_field(c_semowner, "rootNode",
               "Landroidx/compose/ui/node/LayoutNode;", 20, 2);
  int c_semcfg = st_add_class(
      "Landroidx/compose/ui/semantics/SemanticsConfiguration;",
      "Ljava/lang/Object;", 24, 1);
  st_add_field(c_semcfg, "isMergingSemanticsOfDescendants", "Z", 8, 2);
  st_add_field(c_semcfg, "isClearingSemantics", "Z", 12, 2);
  st_add_field(c_semcfg, "props",
               "Landroidx/compose/runtime/collection/MutableScatterMap;",
               16, 2);
  int c_scatter = st_add_class(
      "Landroidx/compose/runtime/collection/MutableScatterMap;",
      "Ljava/lang/Object;", 24, 1);
  st_add_field(c_scatter, "keys", "[Ljava/lang/Object;", 8, 2);
  st_add_field(c_scatter, "values", "[Ljava/lang/Object;", 12, 2);
  st_add_field(c_scatter, "_size", "I", 16, 2);
  int c_semkey = st_add_class(
      "Landroidx/compose/ui/semantics/SemanticsPropertyKey;",
      "Ljava/lang/Object;", 24, 1);
  st_add_field(c_semkey, "name", "Ljava/lang/String;", 8, 2);
  st_add_field(c_semkey, "isImportantForAccessibility", "Z", 12, 2);
  st_add_field(c_semkey, "mergePolicy", "Ljava/lang/Object;", 16, 2);
  int c_mutvec = st_add_class(
      "Landroidx/compose/runtime/collection/MutableVector;",
      "Ljava/lang/Object;", 16, 1);
  st_add_field(c_mutvec, "content", "[Ljava/lang/Object;", 8, 2);
  st_add_field(c_mutvec, "size", "I", 12, 2);
  int c_mutvec_track = st_add_class(
      "Landroidx/compose/runtime/collection/"
      "MutableVectorWithMutationTracking;",
      "Ljava/lang/Object;", 16, 1);
  st_add_field(c_mutvec_track, "vector",
               "Landroidx/compose/runtime/collection/MutableVector;", 8, 2);
  int c_annotated = st_add_class("Landroidx/compose/ui/text/AnnotatedString;",
                                 "Ljava/lang/Object;", 16, 1);
  st_add_field(c_annotated, "text", "Ljava/lang/String;", 8, 2);
  int c_role = st_add_class("Landroidx/compose/ui/semantics/Role;",
                            "Ljava/lang/Object;", 16, 1);
  st_add_field(c_role, "value", "I", 8, 2);
  int c_boolean = st_add_class("Ljava/lang/Boolean;",
                               "Ljava/lang/Object;", 16, 1);
  st_add_field(c_boolean, "value", "Z", 8, 2);
  int c_accessaction = st_add_class(
      "Landroidx/compose/ui/semantics/AccessibilityAction;",
      "Ljava/lang/Object;", 16, 1);
  st_add_field(c_accessaction, "label", "Ljava/lang/String;", 8, 1);
  st_add_field(c_accessaction, "action", "Ljava/lang/Object;", 12, 1);
  int c_singleton = st_add_class("Ljava/util/Collections$SingletonList;",
                                 "Ljava/lang/Object;", 16, 1);
  st_add_field(c_singleton, "element", "Ljava/lang/Object;", 8, 2);
  int c_delegate = st_add_class(
      "Landroidx/compose/ui/node/LayoutNodeLayoutDelegate;",
      "Ljava/lang/Object;", 16, 1);
  st_add_field(c_delegate, "measurePassDelegate",
               "Landroidx/compose/ui/node/MeasurePassDelegate;", 8, 2);
  int c_measure = st_add_class("Landroidx/compose/ui/node/MeasurePassDelegate;",
                               "Ljava/lang/Object;", 40, 1);
  st_add_field(c_measure, "width", "I", 8, 2);
  st_add_field(c_measure, "height", "I", 12, 2);
  st_add_field(c_measure, "measuredSize", "J", 16, 2);
  st_add_field(c_measure, "lastPosition", "J", 24, 2);
  st_add_field(c_measure, "placeOuterCoordinatorPosition", "J", 32, 2);
  int c_lambda = st_add_class("Lcom/example/ClickLambda;",
                              "Ljava/lang/Object;", 8, 1);
  int c_collinfo = st_add_class(
      "Landroidx/compose/ui/semantics/CollectionInfo;",
      "Ljava/lang/Object;", 16, 1);
  st_add_field(c_collinfo, "rowCount", "I", 8, 2);
  st_add_field(c_collinfo, "columnCount", "I", 12, 2);
  int c_unit = st_add_class("Lkotlin/Unit;", "Ljava/lang/Object;", 8, 1);
  (void)c_decor;
  (void)c_object; (void)c_charseq; (void)c_number;
  /* ---- dex + class objects ---- */
  uint32_t dex_size = 0;
  uint64_t dex_begin = st_build_dex(&dex_size);
  for (int i = 0; i < st_nclasses; i++)
    st_classes[i].addr = st_alloc(256);
  st_string_class_addr = st_classes[c_string].addr;
  st_classes[c_string_arr].component_addr = st_classes[c_string].addr;
  st_classes[c_object_arr].component_addr = st_classes[c_object].addr;
  uint64_t loader_obj = st_make_obj(c_loader, 16);
  st_classes[c_probe].loader_addr = loader_obj;
  st_classes[c_adapter].loader_addr = loader_obj;
  st_classes[c_item].loader_addr = loader_obj;
  /* DexFile struct + DexCache object */
  uint64_t dexfile = st_alloc(64);
  st_w64(dexfile + 8, dex_begin);
  st_w32(dexfile + 32, dex_size);
  uint64_t dexcache = st_alloc(32);
  st_wref(dexcache, st_classes[c_object].addr);
  st_wref(dexcache + 8, loader_obj);
  st_wref(dexcache + 12,
          st_make_string("/data/app/com.muse.agent/base.apk!/classes.dex"));
  st_w64(dexcache + 16, dexfile);
  /* fill class objects */
  for (int i = 0; i < st_nclasses; i++) {
    StClass *c = &st_classes[i];
    uint64_t a = c->addr;
    st_wref(a, st_classes[c_class].addr);
    st_wref(a + 8, c->loader_addr);
    st_wref(a + 12, c->component_addr);
    st_wref(a + 16, dexcache);
    st_wref(a + 20, 0);
    st_wref(a + 24, 0);
    st_wref(a + 28, st_make_string(c->desc));
    int super_idx = c->super_desc ? st_class_by_desc(c->super_desc) : -1;
    st_wref(a + 32, super_idx >= 0 ? st_classes[super_idx].addr : 0);
    uint64_t vtable = st_make_array(st_classes[c_object_arr].addr, NULL, 4);
    st_wref(a + 36, vtable);
    /* ifields */
    if (c->nfields > 0) {
      uint64_t arr = st_alloc(4 + (size_t)c->nfields * 16 + 4);
      st_w32(arr, (uint32_t)c->nfields);
      for (int j = 0; j < c->nfields; j++) {
        uint64_t e = arr + 4 + (uint64_t)j * 16;
        st_wref(e, a);
        st_w32(e + 4, (uint32_t)c->fields[j].access);
        st_w32(e + 8, (uint32_t)c->fields[j].dex_idx);
        st_w32(e + 12, (uint32_t)c->fields[j].offset);
      }
      st_w64(a + 40, arr);
    }
    /* methods: one <init> entry of 32 bytes (none for arrays) */
    if (c->desc[0] != '[') {
      int midx = -1;
      for (int m = 0; m < st_ndexmethods; m++)
        if (strcmp(st_dexmethods[m].cls, c->desc) == 0) midx = m;
      uint64_t arr = st_alloc(4 + 32 + 4);
      st_w32(arr, 1);
      st_wref(arr + 4, a);
      st_w32(arr + 8, 0x10001);
      st_w32(arr + 12, (uint32_t)midx);
      st_w64(a + 48, arr);
    }
    int ref_i = 0, ref_s = 0;
    uint32_t bitmap = 0;
    for (int j = 0; j < c->nfields; j++) {
      int is_ref = type_is_ref(c->fields[j].type);
      int is_static = (c->fields[j].access & 0x8) != 0;
      if (is_ref && is_static) ref_s++;
      if (is_ref && !is_static) {
        ref_i++;
        if (c->fields[j].offset / 4 < 32)
          bitmap |= 1u << (c->fields[j].offset / 4);
      }
    }
    int def_idx = 0xffff;
    for (int d = 0; d < st_nclassdefs; d++)
      if (strcmp(st_classdefs[d], c->desc) == 0) def_idx = d;
    st_w32(a + 56, (uint32_t)c->access);
    st_w32(a + 60, 0);
    st_w32(a + 64, 112);
    st_w32(a + 68, 0);
    st_w32(a + 72, (uint32_t)def_idx);
    st_w32(a + 76, (uint32_t)st_type_idx(c->desc));
    st_w32(a + 80, (uint32_t)ref_i);
    st_w32(a + 84, (uint32_t)ref_s);
    st_w32(a + 88, (uint32_t)c->obj_size);
    st_w32(a + 92, (uint32_t)c->obj_size);
    st_w32(a + 96, 0);
    st_w32(a + 100, bitmap);
    st_w32(a + 104, 14);
  }
  /* ---- instances ---- */
  uint64_t item_addrs[3];
  const char *titles[3] = {"Alpha", "Beta", "Gamma"};
  for (int i = 0; i < 3; i++) {
    uint64_t item = st_make_obj(c_item, 24);
    st_wref(item + 8, st_make_string(titles[i]));
    st_w32(item + 12, (uint32_t)(i + 1));
    st_wref(item + 16, st_make_string("hunter2"));
    item_addrs[i] = item;
  }
  uint64_t data_array = st_make_array(st_classes[c_object_arr].addr,
                                      item_addrs, 3);
  uint64_t data_list = st_make_obj(c_arraylist, 16);
  st_wref(data_list + 8, data_array);
  st_w32(data_list + 12, 3);
  uint64_t differ = st_make_obj(c_differ, 16);
  st_wref(differ + 8, data_list);
  st_wref(differ + 12, data_list);
  uint64_t adapter = st_make_obj(c_adapter, 24);
  st_wref(adapter + 8, data_list);
  st_wref(adapter + 12, differ);
  st_w32(adapter + 16, 3);
  uint64_t text_view = st_make_obj(c_textview, 72);
  st_w32(text_view + 8, 0); st_w32(text_view + 12, 0);
  st_w32(text_view + 16, 500); st_w32(text_view + 20, 80);
  st_w32(text_view + 32, 0x7f010001);
  st_w32(text_view + 36, VIEW_CLICKABLE);
  st_wref(text_view + 64, st_make_string("Hello Muse"));
  uint64_t recycler = st_make_obj(c_recycler, 80);
  st_w32(recycler + 8, 0); st_w32(recycler + 12, 80);
  st_w32(recycler + 16, 1080); st_w32(recycler + 20, 2000);
  st_w32(recycler + 36, 0);
  st_wref(recycler + 72, adapter);
  uint64_t children_elems[2] = {text_view, recycler};
  uint64_t children = st_make_array(st_classes[c_object_arr].addr,
                                    children_elems, 2);
  uint64_t root_view = st_make_obj(c_viewgroup, 72);
  st_w32(root_view + 16, 1080); st_w32(root_view + 20, 2400);
  st_wref(root_view + 64, children);
  st_w32(root_view + 68, 2);
  st_wref(text_view + 48, root_view);
  st_wref(recycler + 48, root_view);
  uint64_t attrs = st_make_obj(c_attrs, 32);
  st_w32(attrs + 8, 1); st_w32(attrs + 12, 0);
  st_w32(attrs + 20, 1080); st_w32(attrs + 24, 2400);
  st_wref(attrs + 28, st_make_string("MainWindow"));
  uint64_t display0 = st_make_obj(c_display, 16);
  st_w32(display0 + 8, 0);
  uint64_t display26 = st_make_obj(c_display, 16);
  st_w32(display26 + 8, 26);
  uint64_t view_root = st_make_obj(c_root, 48);
  st_wref(view_root + 8, root_view);
  st_w32(view_root + 12, -1); /* display only via mDisplay, like new ROMs */
  st_wref(view_root + 16, attrs);
  st_wref(view_root + 20, display0);
  st_w32(view_root + 24, 1); /* mAdded */
  st_w32(view_root + 28, 1080);
  st_w32(view_root + 32, 2400);
  uint64_t attach_info = st_make_obj(c_attach, 24);
  st_wref(attach_info + 8, display0);
  st_wref(attach_info + 12, root_view);
  st_wref(attach_info + 16, view_root);
  st_wref(view_root + 40, attach_info);
  st_wref(root_view + 56, attach_info);
  uint64_t roots_elems[1] = {view_root};
  uint64_t roots_array = st_make_array(st_classes[c_object_arr].addr,
                                       roots_elems, 1);
  uint64_t roots_list = st_make_obj(c_arraylist, 16);
  st_wref(roots_list + 8, roots_array);
  st_w32(roots_list + 12, 1);
  uint64_t views_elems[1] = {root_view};
  uint64_t views_list = st_make_obj(c_arraylist, 16);
  st_wref(views_list + 8,
          st_make_array(st_classes[c_object_arr].addr, views_elems, 1));
  st_w32(views_list + 12, 1);
  uint64_t params_elems[1] = {attrs};
  uint64_t params_list = st_make_obj(c_arraylist, 16);
  st_wref(params_list + 8,
          st_make_array(st_classes[c_object_arr].addr, params_elems, 1));
  st_w32(params_list + 12, 1);
  uint64_t windowless_list = st_make_obj(c_arraylist, 16);
  st_wref(windowless_list + 8,
          st_make_array(st_classes[c_object_arr].addr, NULL, 0));
  st_w32(windowless_list + 12, 0);
  uint64_t empty_list = st_make_obj(c_arraylist, 16);
  st_wref(empty_list + 8,
          st_make_array(st_classes[c_object_arr].addr, NULL, 0));
  st_w32(empty_list + 12, 0);
  /* wrapped mRoots: ArrayList subclass, size 0, real list in delegate */
  uint64_t roots_subclass = st_make_obj(c_rootslist, 24);
  st_wref(roots_subclass + 8,
          st_make_array(st_classes[c_object_arr].addr, NULL, 0));
  st_w32(roots_subclass + 12, 0);
  st_wref(roots_subclass + 16, roots_list);
  /* false-positive WMG: right class, garbage list fields */
  uint64_t fake_wmg = st_make_obj(c_wmg, 32);
  st_wref(fake_wmg + 8, st_classes[c_string].addr);
  st_wref(fake_wmg + 12, item_addrs[0]);
  /* dead ViewRootImpl lookalike for heap-scan rejection */
  uint64_t dead_root = st_make_obj(c_root, 48);
  st_w32(dead_root + 12, -1);
  st_wref(dead_root + 20, display0);
  (void)dead_root;
  /* second window on display 26, dormant (mView null) until its test */
  uint64_t attrs2 = st_make_obj(c_attrs, 32);
  st_w32(attrs2 + 8, 1);
  st_w32(attrs2 + 20, 1080); st_w32(attrs2 + 24, 2400);
  st_wref(attrs2 + 28, st_make_string("SecondWindow"));
  uint64_t root_view2 = st_make_obj(c_decor, 72);
  st_w32(root_view2 + 16, 1080); st_w32(root_view2 + 20, 2400);
  uint64_t view_root2 = st_make_obj(c_root, 48);
  st_w32(view_root2 + 12, -1);
  st_wref(view_root2 + 16, attrs2);
  st_wref(view_root2 + 20, display26);
  st_w32(view_root2 + 28, 1080);
  st_w32(view_root2 + 32, 2400);
  uint64_t attach_info2 = st_make_obj(c_attach, 24);
  st_wref(attach_info2 + 8, display26);
  st_wref(attach_info2 + 12, root_view2);
  st_wref(attach_info2 + 16, view_root2);
  st_wref(view_root2 + 40, attach_info2);
  st_wref(root_view2 + 56, attach_info2);
  uint64_t roots2_elems[2] = {view_root, view_root2};
  uint64_t roots_list2 = st_make_obj(c_arraylist, 16);
  st_wref(roots_list2 + 8,
          st_make_array(st_classes[c_object_arr].addr, roots2_elems, 2));
  st_w32(roots_list2 + 12, 2);
  uint64_t views2_elems[2] = {root_view, root_view2};
  uint64_t views_list2 = st_make_obj(c_arraylist, 16);
  st_wref(views_list2 + 8,
          st_make_array(st_classes[c_object_arr].addr, views2_elems, 2));
  st_w32(views_list2 + 12, 2);
  uint64_t params2_elems[2] = {attrs, attrs2};
  uint64_t params_list2 = st_make_obj(c_arraylist, 16);
  st_wref(params_list2 + 8,
          st_make_array(st_classes[c_object_arr].addr, params2_elems, 2));
  st_w32(params_list2 + 12, 2);
  /* ActivityThread -> record -> activity/window -> PhoneWindow */
  uint64_t phone_window = st_make_obj(c_phone, 16);
  st_wref(phone_window + 12, attrs2); /* mDecor set only in its test */
  uint64_t activity_obj = st_make_obj(c_activity, 16);
  st_wref(activity_obj + 8, phone_window);
  uint64_t record = st_make_obj(c_record, 16);
  st_wref(record + 8, activity_obj);
  st_wref(record + 12, phone_window);
  uint64_t map_elems[2] = {item_addrs[0], record};
  uint64_t activities_map = st_make_obj(c_arraymap, 16);
  st_wref(activities_map + 8,
          st_make_array(st_classes[c_object_arr].addr, map_elems, 2));
  st_w32(activities_map + 12, 1);
  uint64_t activity_thread = st_make_obj(c_at, 16);
  st_wref(activity_thread + 8, activities_map);
  (void)activity_thread;
  uint64_t wmg = st_make_obj(c_wmg, 32);
  st_wref(wmg + 8, roots_list);
  st_wref(wmg + 12, views_list);
  st_wref(wmg + 16, params_list);
  st_wref(wmg + 20, windowless_list);
  st_wref(st_classes[c_wmg].addr + 112, wmg); /* sDefault static slot */
  uint64_t wm = st_make_obj(c_wm, 16);
  st_wref(wm + 8, wmg);
  uint64_t probe_array_elems[2] = {st_make_string("one"),
                                   st_make_string("two")};
  uint64_t probe_array = st_make_array(st_classes[c_string_arr].addr,
                                       probe_array_elems, 2);
  uint64_t probe = st_make_obj(c_probe, 56);
  st_wref(probe + 8, st_make_string(PROBE_ASCII));
  st_wref(probe + 12, st_make_string(PROBE_CHINESE));
  st_wref(probe + 16, st_make_string(PROBE_CLASS_DOTTED));
  st_wref(probe + 20, probe_array);
  st_wref(probe + 24, wm);
  st_wref(probe + 28, wmg);
  st_w32(probe + 32, PROBE_SENTINEL);
  st_w64(probe + 40, PROBE_MAGIC_A);
  st_w64(probe + 48, PROBE_MAGIC_B);
  st_w64(st_classes[c_probe].addr + 112, PROBE_STATIC_MAGIC);
  st_wref(st_classes[c_probe].addr + 120, probe);
  st_make_string("needle in a haystack");
  /* ---- Compose instances: root -> tab/fab/password/old(+child) ---- */
  uint64_t cw_obj_arr = st_classes[c_object_arr].addr;
  uint64_t cw_unit = st_make_obj(c_unit, 8);
  uint64_t cw_lambda = st_make_obj(c_lambda, 8);
  /* tab: mergeDescendants, Role=Tab, Selected, OnClick, Text "Apps" */
  uint64_t cw_role_tab = st_make_obj(c_role, 16);
  st_w32(cw_role_tab + 8, 4);
  uint64_t cw_true = st_make_obj(c_boolean, 16);
  st_w32(cw_true + 8, 1);
  uint64_t cw_click = st_make_obj(c_accessaction, 16);
  st_wref(cw_click + 12, cw_lambda);
  const char *cw_tab_names[] = {"Role", "Selected", "OnClick", "Text"};
  uint64_t cw_tab_vals[] = {
    cw_role_tab, cw_true, cw_click,
    st_cw_singleton(c_singleton, st_cw_annotated(c_annotated, "Apps")),
  };
  uint64_t cw_tab_cfg = st_cw_semcfg(c_semcfg, c_scatter, c_semkey,
                                     cw_obj_arr, 1, cw_tab_names,
                                     cw_tab_vals, 4);
  uint64_t cw_tab = st_cw_layout(c_layout, c_mutvec, cw_obj_arr, 2,
                                 cw_tab_cfg, NULL, 0, 87, 53, 227, 273);
  /* fab: TestTag, ContentDescription "Add", Role=Button, OnClick */
  uint64_t cw_role_btn = st_make_obj(c_role, 16);
  st_w32(cw_role_btn + 8, 0);
  uint64_t cw_click2 = st_make_obj(c_accessaction, 16);
  st_wref(cw_click2 + 8, st_make_string("Add thing"));
  st_wref(cw_click2 + 12, cw_lambda);
  const char *cw_fab_names[] = {"TestTag", "ContentDescription", "Role",
                                "OnClick"};
  uint64_t cw_fab_vals[] = {
    st_make_string("add_fab"),
    st_cw_singleton(c_singleton, st_make_string("Add")),
    cw_role_btn, cw_click2,
  };
  uint64_t cw_fab_cfg = st_cw_semcfg(c_semcfg, c_scatter, c_semkey,
                                     cw_obj_arr, 0, cw_fab_names,
                                     cw_fab_vals, 4);
  uint64_t cw_fab = st_cw_layout(c_layout, c_mutvec, cw_obj_arr, 3,
                                 cw_fab_cfg, NULL, 0, 147, 147, 933, 2253);
  /* password node: text must be masked in-process */
  const char *cw_pw_names[] = {"Password", "Text", "EditableText"};
  uint64_t cw_pw_vals[] = {
    cw_unit,
    st_cw_singleton(c_singleton, st_cw_annotated(c_annotated, "hunter2")),
    st_cw_annotated(c_annotated, "hunter2"),
  };
  uint64_t cw_pw_cfg = st_cw_semcfg(c_semcfg, c_scatter, c_semkey,
                                    cw_obj_arr, 0, cw_pw_names,
                                    cw_pw_vals, 3);
  uint64_t cw_pw = st_cw_layout(c_layout, c_mutvec, cw_obj_arr, 4,
                                cw_pw_cfg, NULL, 0, 400, 60, 0, 500);
  /* older Compose: no lastSize/offset (Unspecified sentinel),
   * measure-delegate geometry, children via tracking wrapper */
  const char *cw_oldchild_names[] = {"Text"};
  uint64_t cw_oldchild_vals[] = {
    st_cw_singleton(c_singleton, st_cw_annotated(c_annotated, "OldChild")),
  };
  uint64_t cw_oldchild_cfg = st_cw_semcfg(c_semcfg, c_scatter, c_semkey,
                                          cw_obj_arr, 0,
                                          cw_oldchild_names,
                                          cw_oldchild_vals, 1);
  uint64_t cw_oldchild = st_cw_layout(c_layout, c_mutvec, cw_obj_arr, 6,
                                      cw_oldchild_cfg, NULL, 0,
                                      50, 20, 4, 4);
  uint64_t cw_collinfo = st_make_obj(c_collinfo, 16);
  st_w32(cw_collinfo + 8, 1);
  st_w32(cw_collinfo + 12, 2);
  const char *cw_old_names[] = {"CollectionInfo", "Heading"};
  uint64_t cw_old_vals[] = {cw_collinfo, cw_unit};
  uint64_t cw_old_cfg = st_cw_semcfg(c_semcfg, c_scatter, c_semkey,
                                     cw_obj_arr, 0, cw_old_names,
                                     cw_old_vals, 2);
  uint64_t cw_old = st_cw_layout(c_layout, c_mutvec, cw_obj_arr, 5,
                                 cw_old_cfg, NULL, 0, 0, 0, 0, 0);
  st_w64(cw_old + 40, 9223372034707292159ULL); /* IntOffset.Unspecified */
  uint64_t cw_measure = st_make_obj(c_measure, 40);
  st_w32(cw_measure + 8, 120);
  st_w32(cw_measure + 12, 48);
  st_w64(cw_measure + 16, st_cw_packed(120, 48));
  st_w64(cw_measure + 24, st_cw_packed(80, 2278));
  uint64_t cw_delegate = st_make_obj(c_delegate, 16);
  st_wref(cw_delegate + 8, cw_measure);
  st_wref(cw_old + 48, cw_delegate);
  uint64_t cw_old_kids[1] = {cw_oldchild};
  uint64_t cw_old_vec = st_make_obj(c_mutvec, 16);
  st_wref(cw_old_vec + 8, st_make_array(cw_obj_arr, cw_old_kids, 1));
  st_w32(cw_old_vec + 12, 1);
  uint64_t cw_old_wrapper = st_make_obj(c_mutvec_track, 16);
  st_wref(cw_old_wrapper + 8, cw_old_vec);
  st_wref(cw_old + 20, cw_old_wrapper); /* _foldedChildren */
  uint64_t cw_root_kids[4] = {cw_tab, cw_fab, cw_pw, cw_old};
  uint64_t cw_root = st_cw_layout(c_layout, c_mutvec, cw_obj_arr, 1, 0,
                                  cw_root_kids, 4, 1080, 2400, 0, 0);
  uint64_t cw_owner = st_make_obj(c_semowner, 24);
  st_wref(cw_owner + 20, cw_root);
  uint64_t cw_acv = st_make_obj(c_acv, 88);
  st_wref(cw_acv + 72, cw_root);
  st_wref(cw_acv + 76, cw_owner);
  /* obfuscated ACV: root/semanticsOwner renamed away (ChatGPT shape) */
  uint64_t cw_acv_obf = st_make_obj(c_acv, 88);
  st_wref(cw_acv_obf + 80, item_addrs[0]);
  st_wref(cw_acv_obf + 84, item_addrs[1]);
  (void)cw_tab; (void)cw_fab; (void)cw_pw;
  /* ---- drive the engine ---- */
  G.fake = 1;
  G.fake_base = st_base;
  G.fake_size = st_size;
  G.fake_mem = st_mem;
  G.pid = 12345;
  G.starttime = 999;
  G.prof_loaded = 0;
  profile_defaults(&G.prof);
  reset_caches();
  regions_clear();
  load_maps();
  G.deadline_ms = now_ms() + 10000;
  char json[1024];
  char *resp;
  resp = st_run("{\"mode\":\"calibrate\",\"pid\":12345}");
  st_check("calibrate_ok", resp && strstr(resp, "\"ok\":true") != NULL,
           resp ? "see diag in calibrate response" : "no response");
  st_check("calibrate_wmg_sdefault",
           resp && strstr(resp, "\"wmg_sdefault_off\":112") != NULL,
           "sDefault offset derived as 112");
  st_check("calibrate_string_layout",
           resp && strstr(resp, "\"string_count_off\":8") != NULL &&
           strstr(resp, "\"string_data_off\":16") != NULL,
           "string count@8 data@16");
  st_check("calibrate_class_offsets",
           resp && strstr(resp, "\"class_dex_cache_off\":16") != NULL &&
           strstr(resp, "\"class_ifields_off\":40") != NULL &&
           strstr(resp, "\"class_object_size_off\":88") != NULL,
           "class offsets verified");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"inspect_object\",\"pid\":12345,\"depth\":2,"
           "\"ref\":\"art://12345/999/0x%" PRIx64 "\"}", probe);
  resp = st_run(json);
  st_check("inspect_probe",
           resp && strstr(resp, PROBE_ASCII) != NULL &&
           strstr(resp, "\"magicA\"") != NULL,
           "probe fields + ascii string");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"inspect_object\",\"pid\":12345,\"depth\":1,"
           "\"ref\":\"0x%" PRIx64 "\"}", item_addrs[0]);
  resp = st_run(json);
  st_check("inspect_masks_password",
           resp && strstr(resp, "Alpha") != NULL &&
           strstr(resp, "hunter2") == NULL && strstr(resp, "***") != NULL,
           "password field masked");
  free(resp);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345}");
  st_check("roots", resp && strstr(resp, "MainWindow") != NULL &&
           strstr(resp, "\"display_id\":0") != NULL, "one root, title+display");
  free(resp);
  resp = st_run("{\"mode\":\"view_tree\",\"pid\":12345}");
  st_check("view_tree", resp && strstr(resp, "Hello Muse") != NULL &&
           strstr(resp, "RecyclerView") != NULL &&
           strstr(resp, "\"clickable\":true") != NULL,
           "hierarchy with text + clickable");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"extract_list\",\"pid\":12345,\"offset\":1,\"limit\":1,"
           "\"ref\":\"0x%" PRIx64 "\"}", recycler);
  resp = st_run(json);
  st_check("extract_list_paged",
           resp && strstr(resp, "Beta") != NULL &&
           strstr(resp, "\"total\":3") != NULL &&
           strstr(resp, "candidates") != NULL,
           "adapter data list, page 2 of 3");
  free(resp);
  resp = st_run("{\"mode\":\"find_instances\",\"pid\":12345,"
                "\"class_name\":\"com.example.Item\"}");
  st_check("find_instances", resp && strstr(resp, "\"count\":3") != NULL,
           "3 Item instances");
  free(resp);
  resp = st_run("{\"mode\":\"strsearch\",\"pid\":12345,\"query\":\"needle\"}");
  st_check("strsearch", resp && strstr(resp, "needle in a haystack") != NULL,
           "string content search");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"whorefs\",\"pid\":12345,\"ref\":\"0x%" PRIx64 "\"}",
           item_addrs[1]);
  resp = st_run(json);
  st_check("whorefs", resp && strstr(resp, "holders") != NULL &&
           strstr(resp, "Object[]") != NULL, "array element holder found");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"batch\",\"pid\":12345,\"requests\":["
           "{\"mode\":\"roots\"},"
           "{\"mode\":\"inspect_object\",\"ref\":\"0x%" PRIx64 "\"}]}",
           probe);
  resp = st_run(json);
  st_check("batch", resp && strstr(resp, "\"results\"") != NULL &&
           strstr(resp, "MainWindow") != NULL &&
           strstr(resp, PROBE_ASCII) != NULL, "batch roots+inspect");
  free(resp);

  snprintf(json, sizeof(json),
           "{\"mode\":\"inspect_object\",\"pid\":12345,\"depth\":1,"
           "\"ref\":\"0x%" PRIx64 "\"}", st_classes[c_probe].addr);
  resp = st_run(json);
  st_check("inspect_class_statics",
           resp && strstr(resp, "\"kind\":\"class\"") != NULL &&
           strstr(resp, "STATIC_MAGIC") != NULL,
           "Class object shows static fields");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"extract_list\",\"pid\":12345,\"limit\":2,"
           "\"ref\":\"0x%" PRIx64 "\"}", data_list);
  resp = st_run(json);
  st_check("extract_direct_collection",
           resp && strstr(resp, "\"route\":\"collection\"") != NULL &&
           strstr(resp, "Alpha") != NULL && strstr(resp, "Beta") != NULL,
           "collection route");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"extract_list\",\"pid\":12345,"
           "\"ref\":\"0x%" PRIx64 "\"}", root_view);
  resp = st_run(json);
  st_check("extract_bound_views_degraded",
           resp && strstr(resp, "\"degraded\":true") != NULL &&
           strstr(resp, "Hello Muse") != NULL,
           "bound-view fallback when no adapter");
  free(resp);
  /* ---- roots discovery: fast path stays scan-free ---- */
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345}");
  st_check("roots_fast_path_diag",
           resp && strstr(resp, "\"roots_source\":\"wmg_mRoots\"") != NULL &&
           strstr(resp, "\"fallback_used\":false") != NULL &&
           strstr(resp, "\"heap_scanned\":false") != NULL,
           "consistent mRoots: no fallback, diag present");
  free(resp);
  /* wrapped mRoots (subclass, size 0) but mViews/mParams hold the
   * window: recover via the delegate list inside the wrapper */
  st_wref(wmg + 8, roots_subclass);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345}");
  st_check("roots_wrapped_mroots_deep",
           resp && strstr(resp, "MainWindow") != NULL &&
           strstr(resp, "\"count\":1") != NULL &&
           strstr(resp, "wmg_mRoots_deep") != NULL &&
           strstr(resp, "\"inconsistent_lists\":true") != NULL &&
           strstr(resp, "com.example.RootsList") != NULL,
           "mRoots subclass size0, delegate holds root");
  free(resp);
  /* wrapper with nothing inside: mViews -> AttachInfo chain */
  st_wref(roots_subclass + 16, 0);
  resp = st_run("{\"mode\":\"view_tree\",\"pid\":12345}");
  st_check("roots_mviews_attach_info",
           resp && strstr(resp, "Hello Muse") != NULL &&
           strstr(resp, "wmg_mViews_attach_info") != NULL,
           "view tree recovered via DecorView attach info");
  free(resp);
  st_wref(roots_subclass + 16, roots_list);
  st_wref(wmg + 8, roots_list);
  /* sDefault empty + WMG lists empty: heap ViewRootImpl scan recovers,
   * dead lookalike is rejected with a reason */
  g_cached_wmg = 0; /* fresh-process discovery scenario */
  st_wref(st_classes[c_wmg].addr + 112, 0);
  st_wref(wmg + 8, empty_list);
  st_wref(wmg + 12, empty_list);
  st_wref(wmg + 16, empty_list);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345}");
  st_check("roots_heap_view_root_scan",
           resp && strstr(resp, "MainWindow") != NULL &&
           strstr(resp, "\"count\":1") != NULL &&
           strstr(resp, "heap_view_root_scan") != NULL &&
           strstr(resp, "mView_null_dead_root") != NULL &&
           strstr(resp, "\"fallback_used\":true") != NULL,
           "sDefault empty, heap scan finds live root, rejects dead");
  free(resp);
  /* ActivityThread -> Window -> DecorView path */
  g_cached_wmg = 0; /* fresh-process discovery scenario */
  st_wref(phone_window + 8, root_view2);
  st_wref(view_root2 + 8, root_view2);
  st_w32(view_root2 + 24, 1);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345,\"display_id\":26}");
  st_check("roots_activity_thread_window",
           resp && strstr(resp, "SecondWindow") != NULL &&
           strstr(resp, "activity_thread_window") != NULL &&
           strstr(resp, "\"display_id\":26") != NULL,
           "ActivityThread window decor on display 26");
  free(resp);
  st_wref(phone_window + 8, 0);
  st_wref(view_root2 + 8, 0);
  st_w32(view_root2 + 24, 0);
  st_wref(wmg + 8, roots_list);
  st_wref(wmg + 12, views_list);
  st_wref(wmg + 16, params_list);
  /* sDefault points at a false-positive WMG: scoring rejects it and
   * the heap scan finds the real singleton */
  g_cached_wmg = 0; /* fresh-process discovery scenario */
  st_wref(st_classes[c_wmg].addr + 112, fake_wmg);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345}");
  st_check("roots_multi_wmg_scoring",
           resp && strstr(resp, "MainWindow") != NULL &&
           strstr(resp, "\"count\":1") != NULL &&
           strstr(resp, "\"wmg_found_via\":\"heap_scan\"") != NULL &&
           strstr(resp, "mRoots_not_arraylist") != NULL,
           "fake WMG scored down, real WMG recovered");
  free(resp);
  st_wref(st_classes[c_wmg].addr + 112, wmg);
  /* display filtering across two live windows */
  st_wref(view_root2 + 8, root_view2);
  st_w32(view_root2 + 24, 1);
  st_wref(wmg + 8, roots_list2);
  st_wref(wmg + 12, views_list2);
  st_wref(wmg + 16, params_list2);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345,\"display_id\":26}");
  st_check("roots_display_filter_26",
           resp && strstr(resp, "SecondWindow") != NULL &&
           strstr(resp, "MainWindow") == NULL &&
           strstr(resp, "\"count\":1") != NULL,
           "only display 26 root kept");
  free(resp);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345,\"display_id\":0}");
  st_check("roots_display_filter_0",
           resp && strstr(resp, "MainWindow") != NULL &&
           strstr(resp, "SecondWindow") == NULL &&
           strstr(resp, "\"count\":1") != NULL,
           "only display 0 root kept");
  free(resp);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345}");
  st_check("roots_two_windows",
           resp && strstr(resp, "\"count\":2") != NULL &&
           strstr(resp, "MainWindow") != NULL &&
           strstr(resp, "SecondWindow") != NULL,
           "both windows without filter");
  free(resp);
  /* v1.6: heap-discovered WMG is cached in-process; with sDefault
   * emptied again the next collect_roots reuses it, no heap scan
   * (the QQ batch view_tree+extract_list double-scan fix) */
  st_wref(st_classes[c_wmg].addr + 112, 0);
  resp = st_run("{\"mode\":\"roots\",\"pid\":12345}");
  st_check("roots_cached_wmg_no_heap_scan",
           resp && strstr(resp, "\"count\":2") != NULL &&
           strstr(resp, "cached_wmg_ref") != NULL &&
           strstr(resp, "\"heap_scanned\":false") != NULL,
           "cached WMG reused, heap scan skipped");
  free(resp);
  st_wref(st_classes[c_wmg].addr + 112, wmg);
  st_wref(wmg + 8, roots_list);
  st_wref(wmg + 12, views_list);
  st_wref(wmg + 16, params_list);
  st_wref(view_root2 + 8, 0);
  st_w32(view_root2 + 24, 0);
  /* v1.4 adapter enumeration / explicit no-adapter / stale ref */
  resp = st_run("{\"mode\":\"extract_list\",\"pid\":12345,\"limit\":2}");
  st_check("extract_enumerates_adapters",
           resp && strstr(resp, "\"adapter_status\":\"ok\"") != NULL &&
           strstr(resp, "\"adapters\":[") != NULL &&
           strstr(resp, "\"chosen_adapter_index\":0") != NULL &&
           strstr(resp, "\"adapter_views_found\":1") != NULL &&
           strstr(resp, "Alpha") != NULL,
           "no-target extract enumerates + scores adapter views");
  free(resp);
  resp = st_run("{\"mode\":\"extract_list\",\"pid\":12345,\"limit\":2,"
                "\"max_item_bytes\":4096}");
  st_check("extract_item_budget_valid_json",
           resp && strstr(resp, "\"adapter_status\":\"ok\"") != NULL &&
           strstr(resp, "\"has_more\"") != NULL &&
           strstr(resp, ",\"items_truncated\":true]") == NULL,
           "per-item budget keeps JSON valid");
  free(resp);
  resp = st_run("{\"mode\":\"extract_list\",\"pid\":12345,"
                "\"adapter_index\":5}");
  st_check("extract_adapter_index_range",
           resp && strstr(resp, "adapter_index_out_of_range") != NULL,
           "adapter_index beyond enumeration is explicit");
  free(resp);
  resp = st_run("{\"mode\":\"extract_list\",\"pid\":12345,"
                "\"display_id\":99}");
  st_check("extract_no_adapter_explicit",
           resp && strstr(resp, "\"ok\":true") != NULL &&
           strstr(resp, "\"adapter_status\":\"no_adapter\"") != NULL &&
           strstr(resp, "\"no_adapter_reason\":\"roots_empty\"") != NULL &&
           strstr(resp, "\"degraded\":true") != NULL,
           "no roots -> explicit no_adapter, not opaque failure");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"extract_list\",\"pid\":12345,"
           "\"ref\":\"art://12345/111/0x%" PRIx64 "\"}", recycler);
  resp = st_run(json);
  st_check("extract_stale_ref_no_fallback",
           resp && strstr(resp, "\"code\":\"stale_ref\"") != NULL &&
           strstr(resp, "Alpha") == NULL,
           "stale adapter ref never falls back to another list");
  free(resp);
  resp = st_run("{\"mode\":\"batch\",\"pid\":12345,\"requests\":["
                "{\"mode\":\"view_tree\"},{\"mode\":\"extract_list\","
                "\"limit\":1}]}");
  st_check("batch_consistency_stamp",
           resp && strstr(resp, "\"consistency\"") != NULL &&
           strstr(resp, "\"same_process\":true") != NULL &&
           strstr(resp, "\"batch_snapshot_id\"") != NULL &&
           strstr(resp, "\"snapshot_id\"") != NULL &&
           strstr(resp, "\"visible_effective\"") != NULL,
           "batch + snapshot consistency, effective visibility");
  free(resp);
  /* ---- v2.0 compose_walk: one call, full LayoutNode/semantics ---- */
  snprintf(json, sizeof(json),
           "{\"mode\":\"compose_walk\",\"pid\":12345,\"budget_ms\":4000,"
           "\"max_nodes\":500,\"max_depth\":48,"
           "\"acv_refs\":[\"art://12345/999/0x%" PRIx64 "\"],"
           "\"acv_bounds\":[[0,80,1080,2480]]}", cw_acv);
  resp = st_run(json);
  st_check("compose_walk_basic",
           resp && strstr(resp, "\"mode\":\"compose_walk\"") != NULL &&
           strstr(resp, "\"semantics_available\":true") != NULL &&
           strstr(resp, "\"layout_node_count\":6") != NULL &&
           strstr(resp, "\"semantics_node_count\":5") != NULL &&
           strstr(resp, "\"cfg_total\":5") != NULL &&
           strstr(resp, "\"cfg_fetched\":5") != NULL &&
           strstr(resp, "\"test_tag\":\"add_fab\"") != NULL &&
           strstr(resp, "\"Apps\"") != NULL &&
           strstr(resp, "\"role\":\"Tab\"") != NULL &&
           strstr(resp, "\"merge_descendants\":true") != NULL &&
           strstr(resp, "\"selected\":true") != NULL &&
           strstr(resp, "\"OnClick\"") != NULL &&
           strstr(resp, "ClickLambda") != NULL &&
           strstr(resp, "\"bounds_raw\":\"[227,353][314,406]\"") != NULL &&
           strstr(resp, "\"bounds_raw\":\"[933,2333][1080,2480]\"") != NULL &&
           strstr(resp, "\"degraded\":false") != NULL,
           "single-call walk: text/desc/role/actions/testTag/bounds");
  st_check("compose_walk_password_masked",
           resp && strstr(resp, "hunter2") == NULL &&
           strstr(resp, "***redacted***") != NULL &&
           strstr(resp, "\"password\":true") != NULL,
           "password text masked in-process");
  st_check("compose_walk_delegate_bounds",
           resp && strstr(resp, "\"bounds_source\":\"measure_delegate\"") != NULL &&
           strstr(resp, "\"bounds_raw\":\"[80,2358][200,2406]\"") != NULL &&
           strstr(resp, "\"OldChild\"") != NULL &&
           strstr(resp, "\"collection\":{\"rows\":1,\"cols\":2}") != NULL &&
           strstr(resp, "\"heading\":true") != NULL,
           "older Compose delegate geometry + wrapper children");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"compose_walk\",\"pid\":12345,"
           "\"acv_refs\":[\"art://12345/999/0x%" PRIx64 "\"]}", cw_acv_obf);
  resp = st_run(json);
  st_check("compose_walk_obfuscated",
           resp && strstr(resp, "\"obfuscated\":true") != NULL &&
           strstr(resp, "\"semantics_available\":false") != NULL &&
           strstr(resp, "\"layout_node_count\":0") != NULL &&
           strstr(resp, "\"obfuscated\"") != NULL &&
           strstr(resp, "\"degraded\":true") != NULL,
           "renamed-field build degrades explicitly, no fake tree");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"compose_walk\",\"pid\":12345,\"max_nodes\":2,"
           "\"acv_refs\":[\"art://12345/999/0x%" PRIx64 "\"]}", cw_acv);
  resp = st_run(json);
  st_check("compose_walk_node_cap",
           resp && strstr(resp, "\"layout_node_count\":2") != NULL &&
           strstr(resp, "\"node_cap\"") != NULL &&
           strstr(resp, "\"degraded\":true") != NULL,
           "node cap returns partial tree + named reason");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"compose_walk\",\"pid\":12345,\"max_depth\":1,"
           "\"acv_refs\":[\"art://12345/999/0x%" PRIx64 "\"]}", cw_acv);
  resp = st_run(json);
  st_check("compose_walk_depth_limit",
           resp && strstr(resp, "\"depth_limit\"") != NULL &&
           strstr(resp, "OldChild") == NULL &&
           strstr(resp, "\"degraded\":true") != NULL,
           "depth cap named, deeper nodes omitted");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"compose_walk\",\"pid\":12345,\"budget_ms\":0,"
           "\"acv_refs\":[\"art://12345/999/0x%" PRIx64 "\"]}", cw_acv);
  resp = st_run(json);
  st_check("compose_walk_budget_exceeded",
           resp && strstr(resp, "\"budget_exceeded\"") != NULL &&
           strstr(resp, "\"layout_node_count\":0") != NULL &&
           strstr(resp, "\"degraded\":true") != NULL &&
           strstr(resp, "\"ok\":true") != NULL,
           "zero budget: partial (empty) tree, not an error");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"compose_walk\",\"pid\":12345,"
           "\"acv_refs\":[\"art://12345/999/0x%" PRIx64 "\"]}",
           item_addrs[0]);
  resp = st_run(json);
  st_check("compose_walk_stale_acv",
           resp && strstr(resp, "\"unreadable\":true") != NULL &&
           strstr(resp, "acv_class_mismatch") != NULL &&
           strstr(resp, "\"root_unreadable\"") != NULL &&
           strstr(resp, "\"layout_node_count\":0") != NULL,
           "GC-moved ACV ref rejected by class check");
  free(resp);
  snprintf(json, sizeof(json),
           "{\"mode\":\"batch\",\"pid\":12345,\"requests\":["
           "{\"mode\":\"compose_walk\","
           "\"acv_refs\":[\"art://12345/999/0x%" PRIx64 "\"]}]}", cw_acv);
  resp = st_run(json);
  st_check("compose_walk_in_batch",
           resp && strstr(resp, "\"results\"") != NULL &&
           strstr(resp, "\"mode\":\"compose_walk\"") != NULL &&
           strstr(resp, "\"test_tag\":\"add_fab\"") != NULL,
           "compose_walk also works as a batch sub-request");
  free(resp);
  /* stale ref must be rejected */
  snprintf(json, sizeof(json),
           "{\"mode\":\"inspect_object\",\"pid\":12345,"
           "\"ref\":\"art://12345/111/0x%" PRIx64 "\"}", probe);
  resp = st_run(json);
  st_check("stale_ref_rejected",
           resp && strstr(resp, "stale ref") != NULL,
           "starttime mismatch rejected");
  free(resp);
  sb_addf(out, "{\"ok\":%s,\"mode\":\"_selftest\",\"passed\":%d,\"failed\":%d,"
               "\"checks\":[",
          st_checks_failed == 0 ? "true" : "false",
          st_checks_passed, st_checks_failed);
  if (st_check_buf.s) sb_add(out, st_check_buf.s);
  sb_add(out, "]}");
  sb_free(&st_check_buf);
  munmap(mem, st_size);
  G.fake = 0;
  G.fake_mem = NULL;
#endif
}
#endif /* MUSE_INSPECT_SELFTEST */
