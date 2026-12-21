#ifndef ETA_INSPECT_JSON_H
#define ETA_INSPECT_JSON_H

#include <ctype.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    char *buf;
    size_t len;
    size_t cap;
    bool error;
} JsonWriter;

static inline void jw_init(JsonWriter *jw) {
    jw->cap = 8192;
    jw->len = 0;
    jw->error = false;
    jw->buf = (char *)malloc(jw->cap);
    if (!jw->buf) {
        jw->cap = 0;
        jw->error = true;
    } else {
        jw->buf[0] = '\0';
    }
}

static inline void jw_free(JsonWriter *jw) {
    free(jw->buf);
    jw->buf = NULL;
    jw->len = 0;
    jw->cap = 0;
}

static inline void jw_ensure(JsonWriter *jw, size_t extra) {
    if (jw->error) return;
    if (jw->len + extra + 1 <= jw->cap) return;
    size_t next = jw->cap ? jw->cap * 2 : 8192;
    while (next < jw->len + extra + 1) next *= 2;
    char *nb = (char *)realloc(jw->buf, next);
    if (!nb) {
        jw->error = true;
        return;
    }
    jw->buf = nb;
    jw->cap = next;
}

static inline void jw_raw(JsonWriter *jw, const char *s, size_t n) {
    jw_ensure(jw, n);
    if (jw->error) return;
    memcpy(jw->buf + jw->len, s, n);
    jw->len += n;
    jw->buf[jw->len] = '\0';
}

static inline void jw_c(JsonWriter *jw, char c) {
    jw_raw(jw, &c, 1);
}

static inline void jw_str_n(JsonWriter *jw, const char *s, size_t n) {
    jw_c(jw, '"');
    if (s) {
        for (size_t i = 0; i < n; i++) {
            unsigned char c = (unsigned char)s[i];
            switch (c) {
                case '"': jw_raw(jw, "\\\"", 2); break;
                case '\\': jw_raw(jw, "\\\\", 2); break;
                case '\b': jw_raw(jw, "\\b", 2); break;
                case '\f': jw_raw(jw, "\\f", 2); break;
                case '\n': jw_raw(jw, "\\n", 2); break;
                case '\r': jw_raw(jw, "\\r", 2); break;
                case '\t': jw_raw(jw, "\\t", 2); break;
                default:
                    if (c < 0x20) {
                        char esc[8];
                        snprintf(esc, sizeof(esc), "\\u%04x", c);
                        jw_raw(jw, esc, 6);
                    } else {
                        jw_c(jw, (char)c);
                    }
                    break;
            }
        }
    }
    jw_c(jw, '"');
}

static inline void jw_str(JsonWriter *jw, const char *s) {
    jw_str_n(jw, s, s ? strlen(s) : 0);
}

static inline void jw_key(JsonWriter *jw, bool *first, const char *k) {
    if (!*first) jw_c(jw, ',');
    *first = false;
    jw_str(jw, k);
    jw_c(jw, ':');
}

static inline void jw_bool(JsonWriter *jw, bool v) {
    if (v) jw_raw(jw, "true", 4);
    else jw_raw(jw, "false", 5);
}

static inline void jw_i64(JsonWriter *jw, int64_t v) {
    char tmp[32];
    int n = snprintf(tmp, sizeof(tmp), "%" PRId64, v);
    if (n > 0) jw_raw(jw, tmp, (size_t)n);
}

static inline void jw_u64(JsonWriter *jw, uint64_t v) {
    char tmp[32];
    int n = snprintf(tmp, sizeof(tmp), "%" PRIu64, v);
    if (n > 0) jw_raw(jw, tmp, (size_t)n);
}

static inline void jw_f64(JsonWriter *jw, double v) {
    char tmp[64];
    int n = snprintf(tmp, sizeof(tmp), "%.6g", v);
    if (n > 0) jw_raw(jw, tmp, (size_t)n);
}

static inline void jw_hex_ref(JsonWriter *jw, uint64_t addr) {
    char tmp[24];
    int n = snprintf(tmp, sizeof(tmp), "\"0x%" PRIx64 "\"", addr);
    if (n > 0) jw_raw(jw, tmp, (size_t)n);
}

/* 极简 JSON 只读提取器：支持扁平键值与嵌套 "profile" 对象 */
static const char *json_skip_ws(const char *p) {
    while (p && (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r')) p++;
    return p;
}

static const char *json_skip_value(const char *p) {
    p = json_skip_ws(p);
    if (!p || !*p) return NULL;
    if (*p == '"') {
        p++;
        while (*p && *p != '"') {
            if (*p == '\\' && p[1]) p += 2;
            else p++;
        }
        return *p == '"' ? p + 1 : NULL;
    }
    if (*p == '{' || *p == '[') {
        char open = *p, close = (*p == '{') ? '}' : ']';
        int depth = 1;
        p++;
        while (*p && depth > 0) {
            if (*p == '"') {
                p = json_skip_value(p);
                if (!p) return NULL;
            } else if (*p == open) {
                depth++;
                p++;
            } else if (*p == close) {
                depth--;
                p++;
            } else {
                p++;
            }
        }
        return depth == 0 ? p : NULL;
    }
    while (*p && *p != ',' && *p != '}' && *p != ']' && !isspace((unsigned char)*p)) p++;
    return p;
}

static const char *json_find_in_object(const char *obj, const char *key) {
    if (!obj) return NULL;
    const char *p = json_skip_ws(obj);
    if (*p != '{') return NULL;
    p++;
    size_t klen = strlen(key);
    while (*p) {
        p = json_skip_ws(p);
        if (*p == '}') return NULL;
        if (*p == ',') { p++; continue; }
        if (*p != '"') return NULL;
        p++;
        const char *kstart = p;
        while (*p && *p != '"') {
            if (*p == '\\' && p[1]) p += 2;
            else p++;
        }
        if (*p != '"') return NULL;
        size_t len = (size_t)(p - kstart);
        p++;
        p = json_skip_ws(p);
        if (*p != ':') return NULL;
        p++;
        p = json_skip_ws(p);
        if (len == klen && strncmp(kstart, key, klen) == 0) {
            return p;
        }
        p = json_skip_value(p);
        if (!p) return NULL;
    }
    return NULL;
}

static bool json_get_string(const char *obj, const char *key, char *out, size_t out_sz) {
    const char *v = json_find_in_object(obj, key);
    if (!v || *v != '"') return false;
    v++;
    size_t i = 0;
    while (*v && *v != '"') {
        if (*v == '\\' && v[1]) {
            v++;
            char c = *v++;
            switch (c) {
                case 'n': c = '\n'; break;
                case 'r': c = '\r'; break;
                case 't': c = '\t'; break;
                case '\\': case '"': case '/': break;
                default: break;
            }
            if (i + 1 < out_sz) out[i++] = c;
        } else {
            if (i + 1 < out_sz) out[i++] = *v;
            v++;
        }
    }
    out[i] = '\0';
    return *v == '"';
}

static bool json_get_u64(const char *obj, const char *key, uint64_t *out) {
    const char *v = json_find_in_object(obj, key);
    if (!v) return false;
    if (*v == '"') {
        char buf[64];
        if (!json_get_string(obj, key, buf, sizeof(buf))) return false;
        char *end = NULL;
        uint64_t parsed = strtoull(buf, &end, 0);
        if (end == buf) return false;
        *out = parsed;
        return true;
    }
    if (!isdigit((unsigned char)*v) && *v != '-') return false;
    char *end = NULL;
    uint64_t parsed = strtoull(v, &end, 0);
    if (end == v) return false;
    *out = parsed;
    return true;
}

static bool json_get_i64(const char *obj, const char *key, int64_t *out) {
    const char *v = json_find_in_object(obj, key);
    if (!v) return false;
    if (*v != '-' && !isdigit((unsigned char)*v)) return false;
    char *end = NULL;
    int64_t parsed = strtoll(v, &end, 10);
    if (end == v) return false;
    *out = parsed;
    return true;
}

static bool json_get_bool(const char *obj, const char *key, bool *out) {
    const char *v = json_find_in_object(obj, key);
    if (!v) return false;
    if (strncmp(v, "true", 4) == 0) { *out = true; return true; }
    if (strncmp(v, "false", 5) == 0) { *out = false; return true; }
    return false;
}

static bool is_sensitive_field_name(const char *name) {
    if (!name || !*name) return false;
    char low[128];
    size_t i = 0;
    for (; name[i] && i + 1 < sizeof(low); i++) {
        low[i] = (char)tolower((unsigned char)name[i]);
    }
    low[i] = '\0';
    static const char *const kSensitive[] = {
        "password", "passwd", "pwd", "token", "access_token", "refresh_token",
        "cookie", "secret", "authorization", "auth_header", "session_id",
        "sessionid", "private_key", "credential", "access_key", "secret_key",
        "api_key", "apikey", "id_card", "bank_card", "cvv", "pin_code", NULL
    };
    for (int k = 0; kSensitive[k]; k++) {
        if (strstr(low, kSensitive[k]) != NULL) return true;
    }
    return false;
}

#endif
