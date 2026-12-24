#ifndef ETA_INSPECT_DEX_H
#define ETA_INSPECT_DEX_H

#include "eta_inspect_common.h"

typedef struct {
    int32_t class_super_off;
    int32_t class_dex_cache_off;
    int32_t class_ifields_off;
    int32_t class_sfields_off;
    int32_t class_component_type_off;
    int32_t class_dex_def_idx_off;
    int32_t class_name_off;
    int32_t class_object_size_off;
    int32_t dex_cache_dex_file_off;
    int32_t dex_file_begin_off;
    int32_t dex_file_data_begin_off;
    int32_t art_field_array_header_size;
    int32_t art_field_stride;
    int32_t art_field_decl_class_off;
    int32_t art_field_access_flags_off;
    int32_t art_field_dex_idx_off;
    int32_t art_field_offset_off;
    int32_t string_count_off;
    int32_t string_value_off;
    bool string_count_has_compression_bit;
    int32_t string_compressed_bit;
    int32_t array_length_off;
    int32_t array_ref_data_off;
    uint64_t boot_image_base;
    uint64_t wmg_class_addr;
    int32_t wmg_sdefault_offset;
    bool valid;
} CalibrationProfile;

typedef struct {
    uint64_t dex_file_ptr;
    uint64_t begin;
    uint64_t data_begin;
    bool is_cdex;
    uint32_t string_ids_size;
    uint32_t string_ids_off;
    uint32_t type_ids_size;
    uint32_t type_ids_off;
    uint32_t field_ids_size;
    uint32_t field_ids_off;
    uint32_t class_defs_size;
    uint32_t class_defs_off;
} DexMeta;

typedef struct {
    uint32_t dex_idx;
    uint32_t access_flags;
    uint32_t offset;
    char *name;
    char *type_desc;
} FieldMeta;

typedef struct {
    uint64_t class_addr;
    uint64_t super_addr;
    uint64_t component_type;
    uint32_t object_size;
    uint32_t dex_def_idx;
    DexMeta *dex;
    char *class_name; /* java.lang.String 风格 */
    FieldMeta *ifields;
    size_t ifield_count;
    bool ifields_loaded;
    FieldMeta *sfields;
    size_t sfield_count;
    bool sfields_loaded;
} ClassMeta;

#define MAX_DEX_CACHE 256
#define MAX_CLASS_CACHE 2048

typedef struct {
    TargetProc *proc;
    CalibrationProfile prof;
    DexMeta dexes[MAX_DEX_CACHE];
    size_t dex_count;
    ClassMeta *classes[MAX_CLASS_CACHE];
    size_t class_count;
} ArtContext;

static void art_ctx_init(ArtContext *ctx, TargetProc *proc, const CalibrationProfile *prof) {
    memset(ctx, 0, sizeof(*ctx));
    ctx->proc = proc;
    if (prof) ctx->prof = *prof;
}

static void free_fields(FieldMeta *fields, size_t count) {
    if (!fields) return;
    for (size_t i = 0; i < count; i++) {
        free(fields[i].name);
        free(fields[i].type_desc);
    }
    free(fields);
}

static void art_ctx_free(ArtContext *ctx) {
    for (size_t i = 0; i < ctx->class_count; i++) {
        ClassMeta *cm = ctx->classes[i];
        if (!cm) continue;
        free(cm->class_name);
        free_fields(cm->ifields, cm->ifield_count);
        free_fields(cm->sfields, cm->sfield_count);
        free(cm);
    }
    ctx->class_count = 0;
    ctx->dex_count = 0;
}

static uint64_t read_uleb128(TargetProc *p, uint64_t *addr, bool *ok) {
    uint64_t result = 0;
    int shift = 0;
    for (int i = 0; i < 5; i++) {
        uint8_t b = 0;
        if (!proc_read(p, *addr, &b, 1)) {
            *ok = false;
            return 0;
        }
        (*addr)++;
        result |= (uint64_t)(b & 0x7f) << shift;
        if ((b & 0x80) == 0) {
            *ok = true;
            return result;
        }
        shift += 7;
    }
    *ok = false;
    return 0;
}

static void descriptor_to_classname(const char *desc, char *out, size_t out_sz) {
    if (!desc || !*desc) {
        snprintf(out, out_sz, "<unknown>");
        return;
    }
    if (desc[0] == 'L') {
        size_t i = 0;
        const char *s = desc + 1;
        while (*s && *s != ';' && i + 1 < out_sz) {
            out[i++] = (*s == '/') ? '.' : *s;
            s++;
        }
        out[i] = '\0';
        return;
    }
    size_t i = 0;
    while (desc[i] && i + 1 < out_sz) {
        out[i] = (desc[i] == '/') ? '.' : desc[i];
        i++;
    }
    out[i] = '\0';
}

static bool dex_read_string(TargetProc *p, const DexMeta *dm, uint32_t str_idx, char *out, size_t out_sz) {
    if (!dm || str_idx >= dm->string_ids_size || out_sz == 0) return false;
    uint32_t str_data_off = 0;
    if (!proc_read_u32(p, dm->begin + dm->string_ids_off + (uint64_t)str_idx * 4ULL, &str_data_off)) {
        return false;
    }
    uint64_t addr = dm->is_cdex ? (dm->data_begin + str_data_off) : (dm->begin + str_data_off);
    bool ok = false;
    uint64_t ulen = read_uleb128(p, &addr, &ok);
    if (!ok || ulen > 65536ULL) return false;

    uint8_t raw[384];
    size_t n = 0;
    while (n < sizeof(raw) - 1) {
        uint8_t b = 0;
        if (!proc_read(p, addr + n, &b, 1)) return false;
        if (b == 0) break;
        raw[n++] = b;
    }
    /* MUTF-8 字节数必然 >= UTF-16 长度（仅在未触及截断上限时校验） */
    if (n < sizeof(raw) - 1 && n < (size_t)ulen) return false;
    size_t oi = 0;
    for (size_t i = 0; i < n && oi + 4 < out_sz; i++) {
        if (raw[i] == 0xC0 && i + 1 < n && raw[i + 1] == 0x80) {
            i++;
            continue;
        }
        out[oi++] = (char)raw[i];
    }
    out[oi] = '\0';
    return true;
}

static bool validate_dex_strings(TargetProc *p, const DexMeta *dm) {
    if (!dm || dm->string_ids_size == 0) return false;
    uint32_t check_cnt = dm->string_ids_size < 6U ? dm->string_ids_size : 6U;
    char sample[128];
    for (uint32_t i = 0; i < check_cnt; i++) {
        if (!dex_read_string(p, dm, i, sample, sizeof(sample))) {
            return false;
        }
    }
    return true;
}

static DexMeta *art_load_dex(ArtContext *ctx, uint64_t dex_file_ptr) {
    dex_file_ptr = untag_addr(dex_file_ptr);
    if (dex_file_ptr == 0) return NULL;
    for (size_t i = 0; i < ctx->dex_count; i++) {
        if (ctx->dexes[i].dex_file_ptr == dex_file_ptr) return &ctx->dexes[i];
    }
    if (ctx->dex_count >= MAX_DEX_CACHE) return NULL;

    uint64_t begin = 0;
    if (!proc_read_u64(ctx->proc, dex_file_ptr + (uint64_t)ctx->prof.dex_file_begin_off, &begin)) {
        return NULL;
    }
    begin = untag_addr(begin);
    if (!proc_is_readable(ctx->proc, begin, 112)) return NULL;

    uint8_t hdr[136];
    memset(hdr, 0, sizeof(hdr));
    if (proc_is_readable(ctx->proc, begin, sizeof(hdr))) {
        if (!proc_read(ctx->proc, begin, hdr, sizeof(hdr))) return NULL;
    } else {
        if (!proc_read(ctx->proc, begin, hdr, 116)) return NULL;
    }

    bool is_dex = (memcmp(hdr, "dex\n", 4) == 0);
    bool is_cdex = (memcmp(hdr, "cdex", 4) == 0);
    if (!is_dex && !is_cdex) return NULL;

    DexMeta tmp;
    memset(&tmp, 0, sizeof(tmp));
    tmp.dex_file_ptr = dex_file_ptr;
    tmp.begin = begin;
    tmp.data_begin = begin;
    tmp.is_cdex = is_cdex;
    memcpy(&tmp.string_ids_size, hdr + 56, 4);
    memcpy(&tmp.string_ids_off, hdr + 60, 4);
    memcpy(&tmp.type_ids_size, hdr + 64, 4);
    memcpy(&tmp.type_ids_off, hdr + 68, 4);
    memcpy(&tmp.field_ids_size, hdr + 80, 4);
    memcpy(&tmp.field_ids_off, hdr + 84, 4);
    memcpy(&tmp.class_defs_size, hdr + 96, 4);
    memcpy(&tmp.class_defs_off, hdr + 100, 4);
    if (tmp.string_ids_size == 0 || tmp.string_ids_size > 2000000U || tmp.class_defs_size > 500000U) {
        return NULL;
    }

    if (is_cdex) {
        uint64_t candidates[20];
        size_t cand_cnt = 0;
        if (ctx->prof.dex_file_data_begin_off > 0) {
            uint64_t db = 0;
            if (proc_read_u64(ctx->proc, dex_file_ptr + (uint64_t)ctx->prof.dex_file_data_begin_off, &db)) {
                db = untag_addr(db);
                if (db != 0 && proc_is_readable(ctx->proc, db, 16)) {
                    candidates[cand_cnt++] = db;
                }
            }
        }
        /* CompactDexHeader::data_off_ 通常位于 +124，标准 DexHeader::data_off 在 +108 */
        uint32_t cdex_data_off = 0, std_data_off = 0;
        memcpy(&cdex_data_off, hdr + 124, 4);
        memcpy(&std_data_off, hdr + 108, 4);
        if (cdex_data_off > 0 && proc_is_readable(ctx->proc, begin + cdex_data_off, 16)) {
            candidates[cand_cnt++] = begin + cdex_data_off;
        }
        if (std_data_off > 0 && proc_is_readable(ctx->proc, begin + std_data_off, 16)) {
            candidates[cand_cnt++] = begin + std_data_off;
        }
        /* 扫描 DexFile C++ 对象邻近指针以兼容不同 DEX 子类的 data_begin_ 偏移 */
        for (int32_t poff = 8; poff <= 128 && cand_cnt < 19; poff += 8) {
            if (poff == ctx->prof.dex_file_begin_off || poff == ctx->prof.dex_file_data_begin_off) continue;
            uint64_t pv = 0;
            if (!proc_read_u64(ctx->proc, dex_file_ptr + (uint64_t)poff, &pv)) continue;
            pv = untag_addr(pv);
            if (pv > begin && pv < begin + 128ULL * 1024ULL * 1024ULL && proc_is_readable(ctx->proc, pv, 16)) {
                bool dup = false;
                for (size_t ci = 0; ci < cand_cnt; ci++) {
                    if (candidates[ci] == pv) { dup = true; break; }
                }
                if (!dup) candidates[cand_cnt++] = pv;
            }
        }
        candidates[cand_cnt++] = begin;

        bool validated = false;
        for (size_t ci = 0; ci < cand_cnt; ci++) {
            tmp.data_begin = candidates[ci];
            if (validate_dex_strings(ctx->proc, &tmp)) {
                validated = true;
                break;
            }
        }
        if (!validated) {
            return NULL;
        }
    } else if (!validate_dex_strings(ctx->proc, &tmp)) {
        return NULL;
    }

    DexMeta *dm = &ctx->dexes[ctx->dex_count++];
    *dm = tmp;
    return dm;
}

static bool art_read_string_direct(TargetProc *p, const CalibrationProfile *prof,
                                   uint64_t str_obj, char *out, size_t out_sz, size_t max_chars) {
    if (out_sz == 0) return false;
    out[0] = '\0';
    if (!prof || str_obj < 0x10000ULL || (str_obj & 7ULL) != 0) return false;
    if (prof->string_count_off <= 0 || prof->string_value_off <= 0) return false;

    int32_t raw_count = 0;
    if (!proc_read_i32(p, str_obj + (uint64_t)prof->string_count_off, &raw_count)) return false;

    bool compressed = false;
    uint32_t char_len = 0;
    if (prof->string_count_has_compression_bit) {
        compressed = ((raw_count & 1) == prof->string_compressed_bit);
        char_len = ((uint32_t)raw_count) >> 1;
    } else {
        char_len = (uint32_t)raw_count;
        compressed = false;
    }
    if (char_len > 65536U) return false;
    if (char_len > max_chars) char_len = (uint32_t)max_chars;
    if (char_len == 0) return true;

    uint64_t val_addr = str_obj + (uint64_t)prof->string_value_off;
    if (compressed) {
        uint8_t *tmp = (uint8_t *)malloc(char_len);
        if (!tmp) return false;
        if (!proc_read(p, val_addr, tmp, char_len)) {
            free(tmp);
            return false;
        }
        size_t oi = 0;
        for (uint32_t i = 0; i < char_len && oi + 1 < out_sz; i++) {
            uint8_t c = tmp[i];
            if (c < 0x80) {
                out[oi++] = (char)c;
            } else if (oi + 2 < out_sz) {
                out[oi++] = (char)(0xC0 | (c >> 6));
                out[oi++] = (char)(0x80 | (c & 0x3F));
            }
        }
        out[oi] = '\0';
        free(tmp);
        return true;
    }

    uint16_t *u16 = (uint16_t *)malloc((size_t)char_len * sizeof(uint16_t));
    if (!u16) return false;
    if (!proc_read(p, val_addr, u16, (size_t)char_len * sizeof(uint16_t))) {
        free(u16);
        return false;
    }
    size_t oi = 0;
    for (uint32_t i = 0; i < char_len && oi + 4 < out_sz; i++) {
        uint32_t cp = u16[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < char_len) {
            uint32_t lo = u16[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + (((cp - 0xD800) << 10) | (lo - 0xDC00));
                i++;
            }
        }
        if (cp < 0x80) {
            out[oi++] = (char)cp;
        } else if (cp < 0x800) {
            out[oi++] = (char)(0xC0 | (cp >> 6));
            out[oi++] = (char)(0x80 | (cp & 0x3F));
        } else if (cp < 0x10000) {
            out[oi++] = (char)(0xE0 | (cp >> 12));
            out[oi++] = (char)(0x80 | ((cp >> 6) & 0x3F));
            out[oi++] = (char)(0x80 | (cp & 0x3F));
        } else {
            out[oi++] = (char)(0xF0 | (cp >> 18));
            out[oi++] = (char)(0x80 | ((cp >> 12) & 0x3F));
            out[oi++] = (char)(0x80 | ((cp >> 6) & 0x3F));
            out[oi++] = (char)(0x80 | (cp & 0x3F));
        }
    }
    out[oi] = '\0';
    free(u16);
    return true;
}

static bool dex_read_type(TargetProc *p, const DexMeta *dm, uint32_t type_idx, char *out, size_t out_sz) {
    if (!dm || type_idx >= dm->type_ids_size) return false;
    uint32_t str_idx = 0;
    if (!proc_read_u32(p, dm->begin + dm->type_ids_off + (uint64_t)type_idx * 4ULL, &str_idx)) {
        return false;
    }
    return dex_read_string(p, dm, str_idx, out, out_sz);
}

static bool dex_read_field_info(TargetProc *p, const DexMeta *dm, uint32_t field_idx,
                                char *name_out, size_t name_sz, char *type_out, size_t type_sz) {
    if (!dm || field_idx >= dm->field_ids_size) return false;
    uint8_t raw[8];
    if (!proc_read(p, dm->begin + dm->field_ids_off + (uint64_t)field_idx * 8ULL, raw, 8)) {
        return false;
    }
    uint16_t type_idx = (uint16_t)raw[2] | ((uint16_t)raw[3] << 8);
    uint32_t name_idx = 0;
    memcpy(&name_idx, raw + 4, 4);
    if (!dex_read_string(p, dm, name_idx, name_out, name_sz)) return false;
    if (type_out && type_sz > 0) {
        if (!dex_read_type(p, dm, type_idx, type_out, type_sz)) {
            snprintf(type_out, type_sz, "?");
        }
    }
    return true;
}

static ClassMeta *art_get_class(ArtContext *ctx, uint64_t class_addr) {
    if (class_addr < 0x10000ULL || (class_addr & 7ULL) != 0) return NULL;
    for (size_t i = 0; i < ctx->class_count; i++) {
        if (ctx->classes[i] && ctx->classes[i]->class_addr == class_addr) {
            return ctx->classes[i];
        }
    }
    if (ctx->class_count >= MAX_CLASS_CACHE) return NULL;
    if (!proc_is_readable(ctx->proc, class_addr, 128)) return NULL;

    uint32_t super_ref = 0, dex_cache_ref = 0, comp_ref = 0, obj_size = 0, dex_def_idx = 0;
    if (!proc_read_u32(ctx->proc, class_addr + (uint64_t)ctx->prof.class_super_off, &super_ref)) return NULL;
    if (!proc_read_u32(ctx->proc, class_addr + (uint64_t)ctx->prof.class_dex_cache_off, &dex_cache_ref)) return NULL;
    if (ctx->prof.class_component_type_off > 0) {
        proc_read_u32(ctx->proc, class_addr + (uint64_t)ctx->prof.class_component_type_off, &comp_ref);
    }
    if (ctx->prof.class_object_size_off > 0) {
        proc_read_u32(ctx->proc, class_addr + (uint64_t)ctx->prof.class_object_size_off, &obj_size);
    }
    if (ctx->prof.class_dex_def_idx_off > 0) {
        proc_read_u32(ctx->proc, class_addr + (uint64_t)ctx->prof.class_dex_def_idx_off, &dex_def_idx);
    }

    char name_buf[384];
    name_buf[0] = '\0';
    DexMeta *dm = NULL;
    if (dex_cache_ref != 0) {
        uint64_t dex_file_ptr = 0;
        if (proc_read_u64(ctx->proc, (uint64_t)dex_cache_ref + (uint64_t)ctx->prof.dex_cache_dex_file_off, &dex_file_ptr)) {
            dm = art_load_dex(ctx, dex_file_ptr);
        }
    }

    if (comp_ref != 0) {
        ClassMeta *comp = art_get_class(ctx, (uint64_t)comp_ref);
        if (comp && comp->class_name) {
            snprintf(name_buf, sizeof(name_buf), "%s[]", comp->class_name);
        }
    }
    if (name_buf[0] == '\0' && dm) {
        uint32_t def_idx = dex_def_idx;
        if (def_idx >= dm->class_defs_size && (def_idx & 0xFFFFU) < dm->class_defs_size) {
            def_idx &= 0xFFFFU;
        }
        if (def_idx < dm->class_defs_size) {
            uint32_t class_type_idx = 0;
            if (proc_read_u32(ctx->proc, dm->begin + dm->class_defs_off + (uint64_t)def_idx * 32ULL, &class_type_idx)) {
                char desc[384];
                if (dex_read_type(ctx->proc, dm, class_type_idx, desc, sizeof(desc))) {
                    descriptor_to_classname(desc, name_buf, sizeof(name_buf));
                }
            }
        }
    }
    if (name_buf[0] == '\0' && ctx->prof.class_name_off > 0) {
        uint32_t name_ref = 0;
        if (proc_read_u32(ctx->proc, class_addr + (uint64_t)ctx->prof.class_name_off, &name_ref) && name_ref != 0) {
            char cand[384] = {0};
            if (art_read_string_direct(ctx->proc, &ctx->prof, (uint64_t)name_ref, cand, sizeof(cand), 256) &&
                cand[0] >= 0x20 && cand[0] <= 0x7E) {
                snprintf(name_buf, sizeof(name_buf), "%s", cand);
            }
        }
    }
    if (name_buf[0] == '\0') {
        snprintf(name_buf, sizeof(name_buf), "Class@0x%" PRIx64, class_addr);
    }

    ClassMeta *cm = (ClassMeta *)calloc(1, sizeof(ClassMeta));
    if (!cm) return NULL;
    cm->class_addr = class_addr;
    cm->super_addr = (uint64_t)super_ref;
    cm->component_type = (uint64_t)comp_ref;
    cm->object_size = obj_size;
    cm->dex_def_idx = dex_def_idx;
    cm->dex = dm;
    cm->class_name = strdup(name_buf);
    ctx->classes[ctx->class_count++] = cm;
    return cm;
}

static void load_field_list(ArtContext *ctx, ClassMeta *cm, int32_t fields_ptr_off, int static_filter,
                            FieldMeta **out_arr, size_t *out_cnt) {
    uint64_t arr_ptr = 0;
    if (fields_ptr_off < 0 ||
        !proc_read_u64(ctx->proc, cm->class_addr + (uint64_t)fields_ptr_off, &arr_ptr)) {
        return;
    }
    arr_ptr = untag_addr(arr_ptr);
    if (arr_ptr == 0) return;
    if (!proc_is_readable(ctx->proc, arr_ptr, 16)) return;
    uint32_t count = 0;
    if (!proc_read_u32(ctx->proc, arr_ptr, &count) || count == 0 || count > 2048) {
        return;
    }
    FieldMeta *arr = (FieldMeta *)calloc(count, sizeof(FieldMeta));
    if (!arr) return;
    size_t valid = 0;
    uint64_t base = arr_ptr + (uint64_t)ctx->prof.art_field_array_header_size;
    uint64_t stride = (uint64_t)ctx->prof.art_field_stride;
    for (uint32_t i = 0; i < count; i++) {
        uint64_t faddr = base + (uint64_t)i * stride;
        uint32_t access_flags = 0, dex_idx = 0, offset = 0;
        if (!proc_read_u32(ctx->proc, faddr + (uint64_t)ctx->prof.art_field_access_flags_off, &access_flags)) break;
        if (static_filter == 0 && (access_flags & 0x0008U) != 0) continue;
        if (static_filter == 1 && (access_flags & 0x0008U) == 0) continue;
        if (!proc_read_u32(ctx->proc, faddr + (uint64_t)ctx->prof.art_field_dex_idx_off, &dex_idx)) break;
        if (!proc_read_u32(ctx->proc, faddr + (uint64_t)ctx->prof.art_field_offset_off, &offset)) break;
        char fname[128] = {0}, ftype[128] = {0};
        if (cm->dex && dex_read_field_info(ctx->proc, cm->dex, dex_idx, fname, sizeof(fname), ftype, sizeof(ftype))) {
            arr[valid].dex_idx = dex_idx;
            arr[valid].access_flags = access_flags;
            arr[valid].offset = offset;
            arr[valid].name = strdup(fname);
            arr[valid].type_desc = strdup(ftype);
            valid++;
        } else if (offset >= 8U && offset <= 4096U) {
            snprintf(fname, sizeof(fname), "f_%u", offset);
            arr[valid].dex_idx = dex_idx;
            arr[valid].access_flags = access_flags;
            arr[valid].offset = offset;
            arr[valid].name = strdup(fname);
            arr[valid].type_desc = strdup("?");
            valid++;
        }
    }
    *out_arr = arr;
    *out_cnt = valid;
}

static void ensure_ifields(ArtContext *ctx, ClassMeta *cm) {
    if (!cm || cm->ifields_loaded) return;
    cm->ifields_loaded = true;
    load_field_list(ctx, cm, ctx->prof.class_ifields_off, 0, &cm->ifields, &cm->ifield_count);
}

static void ensure_sfields(ArtContext *ctx, ClassMeta *cm) {
    if (!cm || cm->sfields_loaded) return;
    cm->sfields_loaded = true;
    load_field_list(ctx, cm, ctx->prof.class_sfields_off, 1, &cm->sfields, &cm->sfield_count);
}

static const FieldMeta *find_ifield_hierarchy(ArtContext *ctx, uint64_t class_addr, const char *field_name) {
    uint64_t cur = class_addr;
    for (int depth = 0; depth < 24 && cur != 0; depth++) {
        ClassMeta *cm = art_get_class(ctx, cur);
        if (!cm) break;
        ensure_ifields(ctx, cm);
        for (size_t i = 0; i < cm->ifield_count; i++) {
            if (cm->ifields[i].name && strcmp(cm->ifields[i].name, field_name) == 0) {
                return &cm->ifields[i];
            }
        }
        cur = cm->super_addr;
    }
    return NULL;
}

static const FieldMeta *find_sfield_hierarchy(ArtContext *ctx, uint64_t class_addr, const char *field_name) {
    uint64_t cur = class_addr;
    for (int depth = 0; depth < 16 && cur != 0; depth++) {
        ClassMeta *cm = art_get_class(ctx, cur);
        if (!cm) break;
        ensure_sfields(ctx, cm);
        for (size_t i = 0; i < cm->sfield_count; i++) {
            if (cm->sfields[i].name && strcmp(cm->sfields[i].name, field_name) == 0) {
                return &cm->sfields[i];
            }
        }
        cur = cm->super_addr;
    }
    return NULL;
}

static inline uint64_t art_obj_klass(TargetProc *p, uint64_t obj) {
    if (obj < 0x10000ULL || (obj & 7ULL) != 0) return 0;
    uint32_t k = 0;
    if (!proc_read_u32(p, obj, &k) || k < 0x10000U || (k & 7U) != 0) return 0;
    return (uint64_t)k;
}

__attribute__((unused)) static bool art_class_is_subclass_of(ArtContext *ctx, uint64_t class_addr, const char *target_name) {
    uint64_t cur = class_addr;
    for (int depth = 0; depth < 24 && cur != 0; depth++) {
        ClassMeta *cm = art_get_class(ctx, cur);
        if (!cm) break;
        if (cm->class_name && strcmp(cm->class_name, target_name) == 0) return true;
        cur = cm->super_addr;
    }
    return false;
}

static bool art_read_field_ref(ArtContext *ctx, uint64_t obj, const char *field_name, uint64_t *out_ref) {
    uint64_t k = art_obj_klass(ctx->proc, obj);
    if (!k) return false;
    const FieldMeta *f = find_ifield_hierarchy(ctx, k, field_name);
    if (!f) return false;
    uint32_t v = 0;
    if (!proc_read_u32(ctx->proc, obj + f->offset, &v)) return false;
    *out_ref = (uint64_t)v;
    return true;
}

static bool art_read_field_i32(ArtContext *ctx, uint64_t obj, const char *field_name, int32_t *out_val) {
    uint64_t k = art_obj_klass(ctx->proc, obj);
    if (!k) return false;
    const FieldMeta *f = find_ifield_hierarchy(ctx, k, field_name);
    if (!f) return false;
    return proc_read_i32(ctx->proc, obj + f->offset, out_val);
}

static bool art_read_field_i64(ArtContext *ctx, uint64_t obj, const char *field_name, int64_t *out_val) {
    uint64_t k = art_obj_klass(ctx->proc, obj);
    if (!k) return false;
    const FieldMeta *f = find_ifield_hierarchy(ctx, k, field_name);
    if (!f) return false;
    return proc_read_i64(ctx->proc, obj + f->offset, out_val);
}

static bool art_read_string_utf8(ArtContext *ctx, uint64_t str_obj, char *out, size_t out_sz, size_t max_chars) {
    if (out_sz == 0) return false;
    out[0] = '\0';
    uint64_t k = art_obj_klass(ctx->proc, str_obj);
    if (!k) return false;
    ClassMeta *cm = art_get_class(ctx, k);
    if (!cm || !cm->class_name || strcmp(cm->class_name, "java.lang.String") != 0) return false;
    return art_read_string_direct(ctx->proc, &ctx->prof, str_obj, out, out_sz, max_chars);
}

/* 解包 String / SpannableStringBuilder / SpannableString / StringBuilder */
static bool art_read_char_sequence(ArtContext *ctx, uint64_t obj, char *out, size_t out_sz, size_t max_chars) {
    if (out_sz == 0) return false;
    out[0] = '\0';
    if (obj == 0) return false;
    if (art_read_string_utf8(ctx, obj, out, out_sz, max_chars)) return true;

    uint64_t k = art_obj_klass(ctx->proc, obj);
    if (!k) return false;
    ClassMeta *cm = art_get_class(ctx, k);
    if (!cm || !cm->class_name) return false;

    /* SpannableString / SpannedString 内部 mText 通常就是 String */
    uint64_t inner = 0;
    if (art_read_field_ref(ctx, obj, "mText", &inner) && inner != 0) {
        if (art_read_string_utf8(ctx, inner, out, out_sz, max_chars)) return true;
        /* SpannableStringBuilder 的 mText 是 char[]，配合 mLength / mGapStart / mGapLength */
        uint64_t arr_k = art_obj_klass(ctx->proc, inner);
        ClassMeta *arr_cm = arr_k ? art_get_class(ctx, arr_k) : NULL;
        if (arr_cm && arr_cm->class_name && strcmp(arr_cm->class_name, "char[]") == 0) {
            int32_t arr_len = 0;
            if (proc_read_i32(ctx->proc, inner + (uint64_t)ctx->prof.array_length_off, &arr_len) &&
                arr_len > 0 && arr_len <= 65536) {
                int32_t gap_start = 0, gap_len = 0;
                art_read_field_i32(ctx, obj, "mGapStart", &gap_start);
                art_read_field_i32(ctx, obj, "mGapLength", &gap_len);
                int32_t text_len = arr_len - gap_len;
                if (text_len <= 0 || text_len > arr_len) text_len = arr_len;
                if ((size_t)text_len > max_chars) text_len = (int32_t)max_chars;
                uint16_t *chars = (uint16_t *)malloc((size_t)arr_len * sizeof(uint16_t));
                if (chars && proc_read(ctx->proc, inner + (uint64_t)ctx->prof.array_ref_data_off,
                                       chars, (size_t)arr_len * sizeof(uint16_t))) {
                    size_t oi = 0;
                    int32_t emitted = 0;
                    for (int32_t i = 0; i < arr_len && emitted < text_len && oi + 4 < out_sz; i++) {
                        if (gap_len > 0 && i >= gap_start && i < gap_start + gap_len) continue;
                        uint32_t cp = chars[i];
                        if (cp == 0) continue;
                        emitted++;
                        if (cp < 0x80) out[oi++] = (char)cp;
                        else if (cp < 0x800) {
                            out[oi++] = (char)(0xC0 | (cp >> 6));
                            out[oi++] = (char)(0x80 | (cp & 0x3F));
                        } else {
                            out[oi++] = (char)(0xE0 | (cp >> 12));
                            out[oi++] = (char)(0x80 | ((cp >> 6) & 0x3F));
                            out[oi++] = (char)(0x80 | (cp & 0x3F));
                        }
                    }
                    out[oi] = '\0';
                    free(chars);
                    return true;
                }
                free(chars);
            }
        }
    }
    return false;
}

static bool art_read_object_array_info(ArtContext *ctx, uint64_t arr_obj, uint64_t *data_addr, int32_t *len_out) {
    uint64_t k = art_obj_klass(ctx->proc, arr_obj);
    if (!k) return false;
    ClassMeta *cm = art_get_class(ctx, k);
    if (!cm || cm->component_type == 0) return false;
    int32_t len = 0;
    if (!proc_read_i32(ctx->proc, arr_obj + (uint64_t)ctx->prof.array_length_off, &len)) return false;
    if (len < 0 || len > 1000000) return false;
    *len_out = len;
    *data_addr = arr_obj + (uint64_t)ctx->prof.array_ref_data_off;
    return true;
}

#endif
