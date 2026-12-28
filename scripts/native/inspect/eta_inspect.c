#include "eta_inspect_common.h"
#include "eta_inspect_json.h"
#include "eta_inspect_dex.h"

#define PROBE_MAGIC_A 0x4554415F494E5350ULL /* "ETA_INSP" */
#define PROBE_MAGIC_B 0x3134313531363137ULL /* "14151617" */
#define PROBE_SENTINEL_INT 0x13572468U
#define FLAG_SECURE_MASK 0x00002000

static void print_error_json(const char *code, const char *message) {
    JsonWriter jw;
    jw_init(&jw);
    bool first = true;
    jw_c(&jw, '{');
    jw_key(&jw, &first, "ok"); jw_bool(&jw, false);
    jw_key(&jw, &first, "code"); jw_str(&jw, code);
    jw_key(&jw, &first, "message"); jw_str(&jw, message);
    jw_c(&jw, '}');
    if (!jw.error && jw.buf) puts(jw.buf);
    jw_free(&jw);
}

static uint64_t parse_hex_ref(const char *s) {
    if (!s || !*s) return 0;
    return strtoull(s, NULL, 0);
}

static bool load_profile_from_json(const char *obj, CalibrationProfile *prof) {
    if (!obj) return false;
    memset(prof, 0, sizeof(*prof));
    int64_t v = 0;
    if (!json_get_i64(obj, "class_super_off", &v)) return false; prof->class_super_off = (int32_t)v;
    if (!json_get_i64(obj, "class_dex_cache_off", &v)) return false; prof->class_dex_cache_off = (int32_t)v;
    if (!json_get_i64(obj, "class_ifields_off", &v)) return false; prof->class_ifields_off = (int32_t)v;
    if (!json_get_i64(obj, "class_sfields_off", &v)) return false; prof->class_sfields_off = (int32_t)v;
    if (!json_get_i64(obj, "class_component_type_off", &v)) return false; prof->class_component_type_off = (int32_t)v;
    if (!json_get_i64(obj, "class_dex_def_idx_off", &v)) return false; prof->class_dex_def_idx_off = (int32_t)v;
    prof->class_name_off = -1;
    if (json_get_i64(obj, "class_name_off", &v)) prof->class_name_off = (int32_t)v;
    if (json_get_i64(obj, "class_object_size_off", &v)) prof->class_object_size_off = (int32_t)v;
    if (!json_get_i64(obj, "dex_cache_dex_file_off", &v)) return false; prof->dex_cache_dex_file_off = (int32_t)v;
    if (!json_get_i64(obj, "dex_file_begin_off", &v)) return false; prof->dex_file_begin_off = (int32_t)v;
    if (json_get_i64(obj, "dex_file_data_begin_off", &v)) prof->dex_file_data_begin_off = (int32_t)v;
    if (!json_get_i64(obj, "art_field_array_header_size", &v)) return false; prof->art_field_array_header_size = (int32_t)v;
    if (!json_get_i64(obj, "art_field_stride", &v)) return false; prof->art_field_stride = (int32_t)v;
    prof->art_field_decl_class_off = 0;
    prof->art_field_access_flags_off = 4;
    prof->art_field_dex_idx_off = 8;
    prof->art_field_offset_off = 12;
    if (json_get_i64(obj, "art_field_access_flags_off", &v)) prof->art_field_access_flags_off = (int32_t)v;
    if (json_get_i64(obj, "art_field_dex_idx_off", &v)) prof->art_field_dex_idx_off = (int32_t)v;
    if (json_get_i64(obj, "art_field_offset_off", &v)) prof->art_field_offset_off = (int32_t)v;
    if (!json_get_i64(obj, "string_count_off", &v)) return false; prof->string_count_off = (int32_t)v;
    if (!json_get_i64(obj, "string_value_off", &v)) return false; prof->string_value_off = (int32_t)v;
    bool comp = true;
    json_get_bool(obj, "string_count_has_compression_bit", &comp);
    prof->string_count_has_compression_bit = comp;
    int64_t cbit = 0;
    if (json_get_i64(obj, "string_compressed_bit", &cbit)) prof->string_compressed_bit = (int32_t)cbit;
    if (!json_get_i64(obj, "array_length_off", &v)) return false; prof->array_length_off = (int32_t)v;
    if (!json_get_i64(obj, "array_ref_data_off", &v)) return false; prof->array_ref_data_off = (int32_t)v;
    json_get_u64(obj, "boot_image_base", &prof->boot_image_base);
    json_get_u64(obj, "wmg_class_addr", &prof->wmg_class_addr);
    if (json_get_i64(obj, "wmg_sdefault_offset", &v)) prof->wmg_sdefault_offset = (int32_t)v;
    prof->valid = (prof->wmg_class_addr != 0 && prof->wmg_sdefault_offset >= 0);
    return prof->valid;
}

static char *read_file_text(const char *path, size_t *out_len) {
    FILE *fp = fopen(path, "rb");
    if (!fp) return NULL;
    fseek(fp, 0, SEEK_END);
    long sz = ftell(fp);
    if (sz < 0 || sz > 2 * 1024 * 1024) {
        fclose(fp);
        return NULL;
    }
    fseek(fp, 0, SEEK_SET);
    char *buf = (char *)malloc((size_t)sz + 1);
    if (!buf) {
        fclose(fp);
        return NULL;
    }
    size_t n = fread(buf, 1, (size_t)sz, fp);
    fclose(fp);
    buf[n] = '\0';
    if (out_len) *out_len = n;
    return buf;
}

/* ---------------- 自校准实现 ---------------- */

static bool try_probe_dex_at(TargetProc *p, uint64_t class_addr, int32_t dc_off,
                             int32_t *out_df_off, int32_t *out_begin_off, int32_t *out_db_off,
                             DexMeta *out_dm) {
    uint32_t dc_ref = 0;
    if (!proc_read_u32(p, class_addr + (uint64_t)dc_off, &dc_ref) || dc_ref < 0x10000U || (dc_ref & 7U) != 0) {
        return false;
    }
    if (!proc_is_readable(p, (uint64_t)dc_ref, 96)) return false;

    for (int32_t df_off = 8; df_off <= 96; df_off += 4) {
        uint64_t df_ptr = 0;
        if (!proc_read_u64(p, (uint64_t)dc_ref + (uint64_t)df_off, &df_ptr)) continue;
        df_ptr = untag_addr(df_ptr);
        if (!proc_is_readable(p, df_ptr, 64)) continue;

        for (int32_t b_off = 0; b_off <= 48; b_off += 8) {
            uint64_t begin = 0;
            if (!proc_read_u64(p, df_ptr + (uint64_t)b_off, &begin)) continue;
            begin = untag_addr(begin);
            if (!proc_is_readable(p, begin, 112)) continue;
            uint8_t hdr[136];
            memset(hdr, 0, sizeof(hdr));
            if (proc_is_readable(p, begin, sizeof(hdr))) {
                if (!proc_read(p, begin, hdr, sizeof(hdr))) continue;
            } else if (!proc_read(p, begin, hdr, 116)) {
                continue;
            }
            bool is_dex = memcmp(hdr, "dex\n", 4) == 0;
            bool is_cdex = memcmp(hdr, "cdex", 4) == 0;
            if (!is_dex && !is_cdex) continue;

            DexMeta dm;
            memset(&dm, 0, sizeof(dm));
            dm.dex_file_ptr = df_ptr;
            dm.begin = begin;
            dm.is_cdex = is_cdex;
            dm.data_begin = begin;
            int32_t found_db_off = -1;
            if (is_cdex) {
                for (int32_t db_off = b_off + 8; db_off <= 64; db_off += 8) {
                    uint64_t db = 0;
                    if (proc_read_u64(p, df_ptr + (uint64_t)db_off, &db)) {
                        db = untag_addr(db);
                        if (db > begin && db < begin + 128ULL * 1024ULL * 1024ULL &&
                            proc_is_readable(p, db, 16)) {
                            dm.data_begin = db;
                            found_db_off = db_off;
                            break;
                        }
                    }
                }
                if (found_db_off < 0) {
                    uint32_t cdex_off = 0, std_off = 0;
                    memcpy(&cdex_off, hdr + 124, 4);
                    memcpy(&std_off, hdr + 108, 4);
                    if (cdex_off > 0 && proc_is_readable(p, begin + cdex_off, 16)) {
                        dm.data_begin = begin + cdex_off;
                    } else if (std_off > 0 && proc_is_readable(p, begin + std_off, 16)) {
                        dm.data_begin = begin + std_off;
                    }
                }
            }
            memcpy(&dm.string_ids_size, hdr + 56, 4);
            memcpy(&dm.string_ids_off, hdr + 60, 4);
            memcpy(&dm.type_ids_size, hdr + 64, 4);
            memcpy(&dm.type_ids_off, hdr + 68, 4);
            memcpy(&dm.field_ids_size, hdr + 80, 4);
            memcpy(&dm.field_ids_off, hdr + 84, 4);
            memcpy(&dm.class_defs_size, hdr + 96, 4);
            memcpy(&dm.class_defs_off, hdr + 100, 4);
            if (dm.string_ids_size == 0 || dm.string_ids_size > 1000000 ||
                dm.class_defs_size == 0 || dm.class_defs_size > 200000) {
                continue;
            }
            /* 用第一个类型/类定义验证是否能读出合法描述符 */
            char sample[128];
            if (!dex_read_string(p, &dm, 0, sample, sizeof(sample))) continue;
            *out_df_off = df_off;
            *out_begin_off = b_off;
            *out_db_off = found_db_off;
            *out_dm = dm;
            return true;
        }
    }
    return false;
}

typedef struct {
    int heap_regions;
    uint64_t scanned_pages;
    int magic_hits;
    int best_rank;
    char last_stage[64];
    uint64_t last_wmg_ref;
} CalibDiag;

static inline void diag_set_stage(CalibDiag *diag, int rank, const char *stage) {
    if (rank >= diag->best_rank) {
        diag->best_rank = rank;
        snprintf(diag->last_stage, sizeof(diag->last_stage), "%s", stage);
    }
}

static bool dex_init_from_file_ptr(TargetProc *p, uint64_t df_ptr, int32_t b_off, int32_t db_off, DexMeta *out_dm) {
    df_ptr = untag_addr(df_ptr);
    uint64_t begin = 0;
    if (!proc_read_u64(p, df_ptr + (uint64_t)b_off, &begin)) return false;
    begin = untag_addr(begin);
    if (!proc_is_readable(p, begin, 112)) return false;
    uint8_t hdr[136];
    memset(hdr, 0, sizeof(hdr));
    if (proc_is_readable(p, begin, sizeof(hdr))) {
        if (!proc_read(p, begin, hdr, sizeof(hdr))) return false;
    } else if (!proc_read(p, begin, hdr, 116)) {
        return false;
    }
    bool is_dex = memcmp(hdr, "dex\n", 4) == 0;
    bool is_cdex = memcmp(hdr, "cdex", 4) == 0;
    if (!is_dex && !is_cdex) return false;

    DexMeta dm;
    memset(&dm, 0, sizeof(dm));
    dm.dex_file_ptr = df_ptr;
    dm.begin = begin;
    dm.is_cdex = is_cdex;
    dm.data_begin = begin;
    if (is_cdex) {
        if (db_off >= 0) {
            uint64_t db = 0;
            if (proc_read_u64(p, df_ptr + (uint64_t)db_off, &db)) {
                db = untag_addr(db);
                if (db > begin && db < begin + 128ULL * 1024ULL * 1024ULL &&
                    proc_is_readable(p, db, 16)) {
                    dm.data_begin = db;
                }
            }
        }
        if (dm.data_begin == begin) {
            uint32_t cdex_off = 0, std_off = 0;
            memcpy(&cdex_off, hdr + 124, 4);
            memcpy(&std_off, hdr + 108, 4);
            if (cdex_off > 0 && proc_is_readable(p, begin + cdex_off, 16)) {
                dm.data_begin = begin + cdex_off;
            } else if (std_off > 0 && proc_is_readable(p, begin + std_off, 16)) {
                dm.data_begin = begin + std_off;
            }
        }
    }
    memcpy(&dm.string_ids_size, hdr + 56, 4);
    memcpy(&dm.string_ids_off, hdr + 60, 4);
    memcpy(&dm.type_ids_size, hdr + 64, 4);
    memcpy(&dm.type_ids_off, hdr + 68, 4);
    memcpy(&dm.field_ids_size, hdr + 80, 4);
    memcpy(&dm.field_ids_off, hdr + 84, 4);
    memcpy(&dm.class_defs_size, hdr + 96, 4);
    memcpy(&dm.class_defs_off, hdr + 100, 4);
    if (dm.string_ids_size == 0 || dm.string_ids_size > 1000000 ||
        dm.class_defs_size == 0 || dm.class_defs_size > 200000) {
        return false;
    }
    char sample[128];
    if (!dex_read_string(p, &dm, 0, sample, sizeof(sample))) return false;
    *out_dm = dm;
    return true;
}

static bool match_probe_class_at(TargetProc *p, uint64_t probe_addr, size_t magic_a_off,
                                 CalibrationProfile *prof_out, CalibDiag *diag) {
    uint32_t klass_ref = 0;
    if (!proc_read_u32(p, probe_addr, &klass_ref) || klass_ref < 0x10000U || (klass_ref & 7U) != 0) {
        return false;
    }
    uint64_t klass = (uint64_t)klass_ref;
    if (!proc_is_readable(p, klass, 160)) return false;

    uint32_t meta_klass = 0;
    if (!proc_read_u32(p, klass, &meta_klass) || meta_klass < 0x10000U || (meta_klass & 7U) != 0) {
        return false;
    }
    if (!proc_is_readable(p, (uint64_t)meta_klass, 128)) return false;

    DexMeta dm;
    int32_t dc_off = -1, df_off = -1, b_off = -1, db_off = -1;
    for (int32_t off = 8; off <= 144; off += 4) {
        if (try_probe_dex_at(p, klass, off, &df_off, &b_off, &db_off, &dm)) {
            bool has_probe = false;
            for (uint32_t i = 0; i < dm.class_defs_size && i < 65536; i++) {
                uint32_t tidx = 0;
                if (!proc_read_u32(p, dm.begin + dm.class_defs_off + (uint64_t)i * 32ULL, &tidx)) break;
                char tbuf[192];
                if (dex_read_type(p, &dm, tidx, tbuf, sizeof(tbuf)) &&
                    strstr(tbuf, "AppInspectCalibrationProbe;") != NULL) {
                    has_probe = true;
                    break;
                }
            }
            if (has_probe) {
                dc_off = off;
                break;
            }
        }
    }
    if (dc_off < 0) {
        diag_set_stage(diag, 1, "dex_cache");
        return false;
    }

    CalibrationProfile prof;
    memset(&prof, 0, sizeof(prof));
    prof.class_dex_cache_off = dc_off;
    prof.dex_cache_dex_file_off = df_off;
    prof.dex_file_begin_off = b_off;
    prof.dex_file_data_begin_off = db_off;
    prof.art_field_decl_class_off = 0;
    prof.art_field_access_flags_off = 4;
    prof.art_field_dex_idx_off = 8;
    prof.art_field_offset_off = 12;
    prof.art_field_stride = 16;
    prof.boot_image_base = p->boot_image_base;

    /* 1. 定位 dex_class_def_idx_off */
    prof.class_dex_def_idx_off = -1;
    for (int32_t off = 8; off <= 160; off += 4) {
        uint32_t idx = 0;
        if (!proc_read_u32(p, klass + (uint64_t)off, &idx) || idx >= dm.class_defs_size) continue;
        uint32_t tidx = 0;
        if (!proc_read_u32(p, dm.begin + dm.class_defs_off + (uint64_t)idx * 32ULL, &tidx)) continue;
        char tbuf[192];
        if (dex_read_type(p, &dm, tidx, tbuf, sizeof(tbuf)) &&
            strstr(tbuf, "AppInspectCalibrationProbe;") != NULL) {
            prof.class_dex_def_idx_off = off;
            break;
        }
    }
    if (prof.class_dex_def_idx_off < 0) {
        diag_set_stage(diag, 2, "dex_def_idx");
        return false;
    }

    /* 2. 定位 super_class_off：它的 dex_cache + dex_def_idx 对应 Ljava/lang/Object; */
    prof.class_super_off = -1;
    for (int32_t off = 8; off <= 128; off += 4) {
        if (off == dc_off) continue;
        uint32_t sup = 0;
        if (!proc_read_u32(p, klass + (uint64_t)off, &sup) || sup < 0x10000U || (sup & 7U) != 0) continue;
        if (!proc_is_readable(p, (uint64_t)sup, 144)) continue;
        uint32_t sup_dc = 0, sup_def = 0;
        if (!proc_read_u32(p, (uint64_t)sup + (uint64_t)dc_off, &sup_dc) || sup_dc == 0) continue;
        if (!proc_read_u32(p, (uint64_t)sup + (uint64_t)prof.class_dex_def_idx_off, &sup_def)) continue;
        uint64_t sup_df = 0;
        if (!proc_read_u64(p, (uint64_t)sup_dc + (uint64_t)df_off, &sup_df)) continue;
        sup_df = untag_addr(sup_df);

        DexMeta sdm;
        if (!dex_init_from_file_ptr(p, sup_df, b_off, db_off, &sdm)) {
            int32_t alt_df = -1, alt_b = -1, alt_db = -1;
            if (!try_probe_dex_at(p, (uint64_t)sup, dc_off, &alt_df, &alt_b, &alt_db, &sdm)) continue;
        }
        if (sup_def >= sdm.class_defs_size) continue;
        uint32_t stidx = 0;
        if (!proc_read_u32(p, sdm.begin + sdm.class_defs_off + (uint64_t)sup_def * 32ULL, &stidx)) continue;
        char sname[64];
        if (dex_read_type(p, &sdm, stidx, sname, sizeof(sname)) &&
            strcmp(sname, "Ljava/lang/Object;") == 0) {
            prof.class_super_off = off;
            break;
        }
    }
    if (prof.class_super_off < 0) {
        diag_set_stage(diag, 3, "super_class");
        return false;
    }

    /* 3. 定位 class_ifields_off / art_field_array_header_size / class_sfields_off（兼容合并与分离数组） */
    prof.class_ifields_off = -1;
    prof.class_sfields_off = -1;
    for (int32_t off = 8; off <= 168; off += 4) {
        uint64_t arr_ptr = 0;
        if (!proc_read_u64(p, klass + (uint64_t)off, &arr_ptr)) continue;
        arr_ptr = untag_addr(arr_ptr);
        if (!proc_is_readable(p, arr_ptr, 24)) continue;
        uint32_t cnt = 0;
        if (!proc_read_u32(p, arr_ptr, &cnt) || cnt == 0 || cnt > 256) continue;
        for (int32_t hdr_sz = 4; hdr_sz <= 8; hdr_sz += 4) {
            bool matched_magic_a = false, matched_magic_b = false, matched_static = false;
            for (uint32_t i = 0; i < cnt; i++) {
                uint64_t fa = arr_ptr + (uint64_t)hdr_sz + (uint64_t)i * 16ULL;
                uint32_t decl = 0, af = 0, dex_idx = 0, foff = 0;
                if (!proc_read_u32(p, fa, &decl) || !proc_read_u32(p, fa + 4, &af) ||
                    !proc_read_u32(p, fa + 8, &dex_idx) || !proc_read_u32(p, fa + 12, &foff)) {
                    break;
                }
                if ((uint64_t)decl != klass) break;
                char fname[64] = {0};
                if (!dex_read_field_info(p, &dm, dex_idx, fname, sizeof(fname), NULL, 0)) break;
                if ((af & 0x0008U) == 0 && strcmp(fname, "magicA") == 0 && foff == (uint32_t)magic_a_off) {
                    matched_magic_a = true;
                }
                if ((af & 0x0008U) == 0 && strcmp(fname, "magicB") == 0) {
                    uint64_t val = 0;
                    if (proc_read_u64(p, probe_addr + foff, &val) && val == PROBE_MAGIC_B) matched_magic_b = true;
                }
                if ((af & 0x0008U) != 0 && strcmp(fname, "STATIC_MAGIC") == 0) {
                    matched_static = true;
                }
            }
            if (matched_magic_a && matched_magic_b) {
                prof.class_ifields_off = off;
                prof.art_field_array_header_size = hdr_sz;
            }
            if (matched_static) {
                prof.class_sfields_off = off;
                prof.art_field_array_header_size = hdr_sz;
            }
        }
    }
    if (prof.class_ifields_off < 0) {
        diag_set_stage(diag, 4, "ifields");
        return false;
    }
    if (prof.class_sfields_off < 0) {
        prof.class_sfields_off = prof.class_ifields_off;
    }

    prof.class_object_size_off = -1;

    /* 4. 利用探针字段标定 String / Array / WindowManagerGlobal */
    ArtContext ctx;
    art_ctx_init(&ctx, p, &prof);
    ClassMeta *probe_cm = art_get_class(&ctx, klass);
    if (!probe_cm) { art_ctx_free(&ctx); return false; }
    ensure_ifields(&ctx, probe_cm);

    uint64_t str_ascii_obj = 0, str_utf16_obj = 0, arr_obj = 0, wmg_obj = 0, wm_obj = 0;
    art_read_field_ref(&ctx, probe_addr, "sentinelStr", &str_ascii_obj);
    art_read_field_ref(&ctx, probe_addr, "sentinelUtf16", &str_utf16_obj);
    art_read_field_ref(&ctx, probe_addr, "sentinelArr", &arr_obj);
    art_read_field_ref(&ctx, probe_addr, "windowManagerGlobal", &wmg_obj);
    art_read_field_ref(&ctx, probe_addr, "windowManager", &wm_obj);

    if (!str_ascii_obj || !str_utf16_obj || !arr_obj) {
        diag_set_stage(diag, 5, "probe_refs");
        art_ctx_free(&ctx);
        return false;
    }

    /* 4a. 标定 String 偏移与动态压缩标志位 */
    prof.string_count_off = -1;
    prof.string_value_off = -1;
    for (int32_t coff = 4; coff <= 20; coff += 4) {
        int32_t c_ascii = 0, c_u16 = 0;
        if (!proc_read_i32(p, str_ascii_obj + (uint64_t)coff, &c_ascii) ||
            !proc_read_i32(p, str_utf16_obj + (uint64_t)coff, &c_u16)) continue;
        bool has_comp = false;
        int32_t comp_bit = 0;
        if (((uint32_t)c_ascii >> 1) == 26U && ((uint32_t)c_u16 >> 1) == 8U &&
            ((c_ascii & 1) != (c_u16 & 1))) {
            has_comp = true;
            comp_bit = (c_ascii & 1);
        } else if (c_ascii == 26 && c_u16 == 8) {
            has_comp = false;
        } else {
            continue;
        }
        for (int32_t voff = coff + 4; voff <= 32; voff += 4) {
            char buf[32] = {0};
            if (proc_read(p, str_ascii_obj + (uint64_t)voff, buf, 26) &&
                memcmp(buf, "ETA_INSPECT_CALIB_ASCII_OK", 26) == 0) {
                prof.string_count_off = coff;
                prof.string_value_off = voff;
                prof.string_count_has_compression_bit = has_comp;
                prof.string_compressed_bit = comp_bit;
                break;
            }
        }
        if (prof.string_count_off >= 0) break;
    }
    if (prof.string_count_off < 0) {
        diag_set_stage(diag, 6, "string");
        art_ctx_free(&ctx);
        return false;
    }

    /* 4a-bis. 标定 Class.name_ 偏移，作为 DEX 元数据缺失时的类名兜底 */
    prof.class_name_off = -1;
    uint64_t probe_name_obj = 0;
    art_read_field_ref(&ctx, probe_addr, "probeClassName", &probe_name_obj);
    for (int32_t noff = 8; noff <= 128; noff += 4) {
        uint32_t nref = 0;
        if (!proc_read_u32(p, klass + (uint64_t)noff, &nref) || nref < 0x10000U || (nref & 7U) != 0) continue;
        if (probe_name_obj != 0 && (uint64_t)nref == probe_name_obj) {
            prof.class_name_off = noff;
            break;
        }
        char cname[192] = {0};
        if (art_read_string_direct(p, &prof, (uint64_t)nref, cname, sizeof(cname), 180) &&
            strstr(cname, "AppInspectCalibrationProbe") != NULL) {
            prof.class_name_off = noff;
            break;
        }
    }
    ctx.prof = prof;

    /* 4b. 标定 Array 偏移 & component_type_off */
    uint64_t arr_klass = art_obj_klass(p, arr_obj);
    if (!arr_klass) { art_ctx_free(&ctx); return false; }
    uint64_t str_klass = art_obj_klass(p, str_ascii_obj);
    prof.class_component_type_off = -1;
    for (int32_t off = 4; off <= 128; off += 4) {
        uint32_t comp = 0;
        if (proc_read_u32(p, arr_klass + (uint64_t)off, &comp) && (uint64_t)comp == str_klass) {
            prof.class_component_type_off = off;
            break;
        }
    }
    if (prof.class_component_type_off < 0) {
        diag_set_stage(diag, 7, "component_type");
        art_ctx_free(&ctx);
        return false;
    }

    prof.array_length_off = -1;
    prof.array_ref_data_off = -1;
    ctx.prof = prof;
    for (int32_t loff = 4; loff <= 16; loff += 4) {
        int32_t alen = 0;
        if (!proc_read_i32(p, arr_obj + (uint64_t)loff, &alen) || alen != 2) continue;
        for (int32_t doff = loff + 4; doff <= 24; doff += 4) {
            uint32_t e0 = 0, e1 = 0;
            if (!proc_read_u32(p, arr_obj + (uint64_t)doff, &e0) ||
                !proc_read_u32(p, arr_obj + (uint64_t)doff + 4, &e1)) continue;
            char s0[32] = {0}, s1[32] = {0};
            if (art_read_string_utf8(&ctx, e0, s0, sizeof(s0), 30) &&
                art_read_string_utf8(&ctx, e1, s1, sizeof(s1), 30) &&
                strcmp(s0, "ETA_ARR_0") == 0 && strcmp(s1, "ETA_ARR_1") == 0) {
                prof.array_length_off = loff;
                prof.array_ref_data_off = doff;
                break;
            }
        }
        if (prof.array_length_off >= 0) break;
    }
    if (prof.array_length_off < 0) {
        diag_set_stage(diag, 8, "array");
        art_ctx_free(&ctx);
        return false;
    }

    /* 4c. 双路径标定 WindowManagerGlobal：直读或经由 WindowManagerImpl.mGlobal 读 */
    if (wmg_obj == 0 && wm_obj != 0) {
        art_read_field_ref(&ctx, wm_obj, "mGlobal", &wmg_obj);
    }
    diag->last_wmg_ref = wmg_obj;
    if (wmg_obj != 0) {
        uint64_t wmg_k = art_obj_klass(p, wmg_obj);
        if (wmg_k) {
            const FieldMeta *sf = find_sfield_hierarchy(&ctx, wmg_k, "sDefaultWindowManager");
            if (!sf) {
                for (int32_t soff = 8; soff <= 168 && !sf; soff += 4) {
                    if (soff == prof.class_ifields_off) continue;
                    prof.class_sfields_off = soff;
                    ctx.prof.class_sfields_off = soff;
                    ClassMeta *wcm = art_get_class(&ctx, wmg_k);
                    if (wcm) {
                        wcm->sfields_loaded = false;
                        free_fields(wcm->sfields, wcm->sfield_count);
                        wcm->sfields = NULL;
                        wcm->sfield_count = 0;
                        sf = find_sfield_hierarchy(&ctx, wmg_k, "sDefaultWindowManager");
                    }
                }
            }
            if (sf) {
                uint32_t check_ref = 0;
                if (proc_read_u32(p, wmg_k + sf->offset, &check_ref) && (uint64_t)check_ref == wmg_obj) {
                    prof.wmg_class_addr = wmg_k;
                    prof.wmg_sdefault_offset = (int32_t)sf->offset;
                }
            }
        }
    }

    art_ctx_free(&ctx);
    prof.valid = (prof.wmg_class_addr != 0 && prof.wmg_sdefault_offset >= 0);
    if (prof.valid) {
        diag_set_stage(diag, 10, "ok");
        *prof_out = prof;
        return true;
    }
    diag_set_stage(diag, 9, "wmg");
    return false;
}

static int cmd_calibrate(pid_t pid) {
    char code[64] = {0}, msg[256] = {0};
    TargetProc proc;
    if (proc_open(&proc, pid, 7000, code, sizeof(code), msg, sizeof(msg)) != 0) {
        print_error_json(code, msg);
        return 1;
    }

    CalibrationProfile prof;
    memset(&prof, 0, sizeof(prof));
    CalibDiag diag;
    memset(&diag, 0, sizeof(diag));
    snprintf(diag.last_stage, sizeof(diag.last_stage), "scan");
    bool found = false;

    uint8_t page_buf[PAGE_SIZE_BYTES + 256];
    uint64_t pm_entries[256];

    for (size_t ri = 0; ri < proc.region_count && !found && !proc_timed_out(&proc); ri++) {
        const MemRegion *r = &proc.regions[ri];
        if (!r->is_dalvik_heap) continue;
        if (strstr(r->name, "large object") != NULL) continue;
        diag.heap_regions++;

        uint64_t addr = r->start & INSPECT_PAGE_MASK;
        while (addr < r->end && !found && !proc_timed_out(&proc)) {
            size_t total_pages = (size_t)((r->end - addr + PAGE_SIZE_BYTES - 1) / PAGE_SIZE_BYTES);
            if (total_pages > 256) total_pages = 256;
            size_t pm_cnt = proc_read_pagemap_batch(&proc, addr, total_pages, pm_entries);

            for (size_t pi = 0; pi < total_pages && !found && !proc_timed_out(&proc); pi++) {
                uint64_t page_addr = addr + (uint64_t)pi * PAGE_SIZE_BYTES;
                if (pm_cnt > pi && (pm_entries[pi] & ((1ULL << 63) | (1ULL << 62))) == 0) {
                    continue;
                }
                size_t to_read = PAGE_SIZE_BYTES;
                if (page_addr + to_read > r->end) to_read = (size_t)(r->end - page_addr);
                if (proc_raw_read(&proc, page_addr, page_buf, to_read) != (ssize_t)to_read) continue;
                diag.scanned_pages++;

                for (size_t off = 0; off + 8 <= to_read; off += 8) {
                    uint64_t v = 0;
                    memcpy(&v, page_buf + off, 8);
                    if (v != PROBE_MAGIC_A) continue;
                    diag.magic_hits++;
                    uint64_t magic_addr = page_addr + off;
                    for (size_t back = 8; back <= 256 && magic_addr >= r->start + back; back += 8) {
                        if (match_probe_class_at(&proc, magic_addr - back, back, &prof, &diag)) {
                            found = true;
                            break;
                        }
                    }
                    if (found) break;
                }
            }
            addr += (uint64_t)total_pages * PAGE_SIZE_BYTES;
        }
    }

    proc_close(&proc);

    if (!found) {
        char dmsg[256];
        snprintf(dmsg, sizeof(dmsg),
                 "Probe calibration failed (regions=%d, pages=%" PRIu64 ", hits=%d, stage=%s, wmg=0x%" PRIx64 ")",
                 diag.heap_regions, diag.scanned_pages, diag.magic_hits, diag.last_stage, diag.last_wmg_ref);
        print_error_json("CALIBRATION_PROBE_NOT_FOUND", dmsg);
        return 1;
    }

    JsonWriter jw;
    jw_init(&jw);
    bool first = true;
    jw_c(&jw, '{');
    jw_key(&jw, &first, "ok"); jw_bool(&jw, true);
    jw_key(&jw, &first, "profile");
    {
        bool pf = true;
        jw_c(&jw, '{');
        jw_key(&jw, &pf, "class_super_off"); jw_i64(&jw, prof.class_super_off);
        jw_key(&jw, &pf, "class_dex_cache_off"); jw_i64(&jw, prof.class_dex_cache_off);
        jw_key(&jw, &pf, "class_ifields_off"); jw_i64(&jw, prof.class_ifields_off);
        jw_key(&jw, &pf, "class_sfields_off"); jw_i64(&jw, prof.class_sfields_off);
        jw_key(&jw, &pf, "class_component_type_off"); jw_i64(&jw, prof.class_component_type_off);
        jw_key(&jw, &pf, "class_dex_def_idx_off"); jw_i64(&jw, prof.class_dex_def_idx_off);
        jw_key(&jw, &pf, "class_name_off"); jw_i64(&jw, prof.class_name_off);
        jw_key(&jw, &pf, "dex_cache_dex_file_off"); jw_i64(&jw, prof.dex_cache_dex_file_off);
        jw_key(&jw, &pf, "dex_file_begin_off"); jw_i64(&jw, prof.dex_file_begin_off);
        jw_key(&jw, &pf, "dex_file_data_begin_off"); jw_i64(&jw, prof.dex_file_data_begin_off);
        jw_key(&jw, &pf, "art_field_array_header_size"); jw_i64(&jw, prof.art_field_array_header_size);
        jw_key(&jw, &pf, "art_field_stride"); jw_i64(&jw, prof.art_field_stride);
        jw_key(&jw, &pf, "string_count_off"); jw_i64(&jw, prof.string_count_off);
        jw_key(&jw, &pf, "string_value_off"); jw_i64(&jw, prof.string_value_off);
        jw_key(&jw, &pf, "string_count_has_compression_bit"); jw_bool(&jw, prof.string_count_has_compression_bit);
        jw_key(&jw, &pf, "string_compressed_bit"); jw_i64(&jw, prof.string_compressed_bit);
        jw_key(&jw, &pf, "array_length_off"); jw_i64(&jw, prof.array_length_off);
        jw_key(&jw, &pf, "array_ref_data_off"); jw_i64(&jw, prof.array_ref_data_off);
        jw_key(&jw, &pf, "boot_image_base"); jw_hex_ref(&jw, prof.boot_image_base);
        jw_key(&jw, &pf, "wmg_class_addr"); jw_hex_ref(&jw, prof.wmg_class_addr);
        jw_key(&jw, &pf, "wmg_sdefault_offset"); jw_i64(&jw, prof.wmg_sdefault_offset);
        jw_c(&jw, '}');
    }
    jw_c(&jw, '}');
    if (!jw.error && jw.buf) puts(jw.buf);
    jw_free(&jw);
    return 0;
}

/* ---------------- 通用集合读取辅助 ---------------- */

static bool read_list_or_array(ArtContext *ctx, uint64_t obj, uint64_t **out_items, int32_t *out_len) {
    *out_items = NULL;
    *out_len = 0;
    if (obj == 0) return false;
    uint64_t k = art_obj_klass(ctx->proc, obj);
    if (!k) return false;
    ClassMeta *cm = art_get_class(ctx, k);
    if (!cm || !cm->class_name) return false;

    uint64_t data_addr = 0;
    int32_t len = 0;
    if (cm->component_type != 0) {
        if (!art_read_object_array_info(ctx, obj, &data_addr, &len)) return false;
    } else {
        int32_t size = 0;
        uint64_t element_arr = 0;
        if (art_read_field_ref(ctx, obj, "elementData", &element_arr) && element_arr != 0) {
            art_read_field_i32(ctx, obj, "size", &size);
            int32_t cap = 0;
            if (!art_read_object_array_info(ctx, element_arr, &data_addr, &cap)) return false;
            len = (size >= 0 && size <= cap) ? size : cap;
        } else if (art_read_field_ref(ctx, obj, "array", &element_arr) && element_arr != 0) {
            /* Collections$UnmodifiableRandomAccessList / Arrays$ArrayList */
            if (!art_read_object_array_info(ctx, element_arr, &data_addr, &len)) return false;
        } else if (art_read_field_ref(ctx, obj, "a", &element_arr) && element_arr != 0) {
            if (!art_read_object_array_info(ctx, element_arr, &data_addr, &len)) return false;
        } else if (art_read_field_ref(ctx, obj, "list", &element_arr) && element_arr != 0) {
            return read_list_or_array(ctx, element_arr, out_items, out_len);
        } else if (art_read_field_ref(ctx, obj, "mList", &element_arr) && element_arr != 0) {
            return read_list_or_array(ctx, element_arr, out_items, out_len);
        } else {
            return false;
        }
    }

    if (len <= 0) {
        *out_len = 0;
        return true;
    }
    if (len > 4096) len = 4096;
    uint32_t *raw = (uint32_t *)malloc((size_t)len * sizeof(uint32_t));
    uint64_t *items = (uint64_t *)malloc((size_t)len * sizeof(uint64_t));
    if (!raw || !items) {
        free(raw);
        free(items);
        return false;
    }
    if (!proc_read(ctx->proc, data_addr, raw, (size_t)len * sizeof(uint32_t))) {
        free(raw);
        free(items);
        return false;
    }
    for (int32_t i = 0; i < len; i++) items[i] = (uint64_t)raw[i];
    free(raw);
    *out_items = items;
    *out_len = len;
    return true;
}

/* ---------------- 序列化任意 Java 对象 ---------------- */

static void emit_java_value(ArtContext *ctx, JsonWriter *jw, uint64_t obj, const char *field_name,
                            int depth, int max_depth, bool redact_sensitive, int max_items) {
    if (obj == 0) {
        jw_raw(jw, "null", 4);
        return;
    }
    if (redact_sensitive && field_name && is_sensitive_field_name(field_name)) {
        jw_str(jw, "[REDACTED]");
        return;
    }
    char str_buf[1024];
    if (art_read_char_sequence(ctx, obj, str_buf, sizeof(str_buf), 512)) {
        jw_str(jw, str_buf);
        return;
    }

    uint64_t k = art_obj_klass(ctx->proc, obj);
    ClassMeta *cm = k ? art_get_class(ctx, k) : NULL;
    if (!cm || !cm->class_name) {
        jw_hex_ref(jw, obj);
        return;
    }

    /* 包装类数值 */
    if (strcmp(cm->class_name, "java.lang.Integer") == 0 ||
        strcmp(cm->class_name, "java.lang.Short") == 0 ||
        strcmp(cm->class_name, "java.lang.Byte") == 0) {
        int32_t iv = 0;
        if (art_read_field_i32(ctx, obj, "value", &iv)) { jw_i64(jw, iv); return; }
    } else if (strcmp(cm->class_name, "java.lang.Long") == 0) {
        int64_t lv = 0;
        if (art_read_field_i64(ctx, obj, "value", &lv)) { jw_i64(jw, lv); return; }
    } else if (strcmp(cm->class_name, "java.lang.Boolean") == 0) {
        int32_t bv = 0;
        const FieldMeta *f = find_ifield_hierarchy(ctx, k, "value");
        if (f) {
            uint8_t b = 0;
            if (proc_read(ctx->proc, obj + f->offset, &b, 1)) { jw_bool(jw, b != 0); return; }
        }
        (void)bv;
    }

    /* 集合或数组 */
    uint64_t *items = NULL;
    int32_t item_len = 0;
    if (read_list_or_array(ctx, obj, &items, &item_len)) {
        jw_c(jw, '[');
        int32_t limit = item_len < max_items ? item_len : max_items;
        for (int32_t i = 0; i < limit; i++) {
            if (i > 0) jw_c(jw, ',');
            if (depth < max_depth) {
                emit_java_value(ctx, jw, items[i], NULL, depth + 1, max_depth, redact_sensitive, max_items);
            } else {
                jw_hex_ref(jw, items[i]);
            }
        }
        jw_c(jw, ']');
        free(items);
        return;
    }

    if (depth >= max_depth) {
        bool f = true;
        jw_c(jw, '{');
        jw_key(jw, &f, "_ref"); jw_hex_ref(jw, obj);
        jw_key(jw, &f, "_class"); jw_str(jw, cm->class_name);
        jw_c(jw, '}');
        return;
    }

    /* 沿继承链展开实例字段（忽略 android. / java.lang.Object 基类噪声） */
    bool first = true;
    jw_c(jw, '{');
    jw_key(jw, &first, "_ref"); jw_hex_ref(jw, obj);
    jw_key(jw, &first, "_class"); jw_str(jw, cm->class_name);

    uint64_t cur = k;
    int emitted_fields = 0;
    for (int hop = 0; hop < 8 && cur != 0 && emitted_fields < 48 && !proc_timed_out(ctx->proc); hop++) {
        ClassMeta *cur_cm = art_get_class(ctx, cur);
        if (!cur_cm || !cur_cm->class_name) break;
        if (strcmp(cur_cm->class_name, "java.lang.Object") == 0) break;
        ensure_ifields(ctx, cur_cm);
        for (size_t i = 0; i < cur_cm->ifield_count && emitted_fields < 48; i++) {
            const FieldMeta *f = &cur_cm->ifields[i];
            if (!f->name || !f->type_desc) continue;
            char td = f->type_desc[0];
            if (redact_sensitive && is_sensitive_field_name(f->name)) {
                jw_key(jw, &first, f->name);
                jw_str(jw, "[REDACTED]");
                emitted_fields++;
                continue;
            }
            if (td == 'I') {
                int32_t v = 0;
                if (proc_read_i32(ctx->proc, obj + f->offset, &v)) {
                    jw_key(jw, &first, f->name); jw_i64(jw, v); emitted_fields++;
                }
            } else if (td == 'J') {
                int64_t v = 0;
                if (proc_read_i64(ctx->proc, obj + f->offset, &v)) {
                    jw_key(jw, &first, f->name); jw_i64(jw, v); emitted_fields++;
                }
            } else if (td == 'Z') {
                uint8_t v = 0;
                if (proc_read(ctx->proc, obj + f->offset, &v, 1)) {
                    jw_key(jw, &first, f->name); jw_bool(jw, v != 0); emitted_fields++;
                }
            } else if (td == 'F') {
                float v = 0.0f;
                if (proc_read(ctx->proc, obj + f->offset, &v, 4)) {
                    jw_key(jw, &first, f->name); jw_f64(jw, (double)v); emitted_fields++;
                }
            } else if (td == 'D') {
                double v = 0.0;
                if (proc_read(ctx->proc, obj + f->offset, &v, 8)) {
                    jw_key(jw, &first, f->name); jw_f64(jw, v); emitted_fields++;
                }
            } else if (td == 'L' || td == '[') {
                uint32_t ref = 0;
                if (proc_read_u32(ctx->proc, obj + f->offset, &ref) && ref != 0) {
                    jw_key(jw, &first, f->name);
                    emit_java_value(ctx, jw, (uint64_t)ref, f->name, depth + 1, max_depth, redact_sensitive, max_items);
                    emitted_fields++;
                }
            } else if (td == '?') {
                uint32_t ref = 0;
                if (proc_read_u32(ctx->proc, obj + f->offset, &ref) &&
                    ref >= 0x10000U && (ref & 7U) == 0) {
                    uint64_t rk = art_obj_klass(ctx->proc, (uint64_t)ref);
                    if (rk != 0 && art_obj_klass(ctx->proc, rk) != 0 && art_get_class(ctx, rk) != NULL) {
                        jw_key(jw, &first, f->name);
                        emit_java_value(ctx, jw, (uint64_t)ref, f->name, depth + 1, max_depth, redact_sensitive, max_items);
                        emitted_fields++;
                    }
                }
            }
        }
        cur = cur_cm->super_addr;
    }
    jw_c(jw, '}');
}

/* ---------------- 定位 WindowManagerGlobal 与窗口 ---------------- */

typedef struct {
    uint64_t root_obj;
    uint64_t view_obj;
    int32_t display_id;
    int32_t win_left;
    int32_t win_top;
    int32_t win_right;
    int32_t win_bottom;
    int32_t flags;
    bool is_secure;
    char title[192];
} WindowEntry;

static uint64_t resolve_wmg_singleton(ArtContext *ctx) {
    int64_t delta = 0;
    if (ctx->prof.boot_image_base != 0 && ctx->proc->boot_image_base != 0) {
        delta = (int64_t)ctx->proc->boot_image_base - (int64_t)ctx->prof.boot_image_base;
    }
    uint64_t wmg_class = (uint64_t)((int64_t)ctx->prof.wmg_class_addr + delta);
    if (!proc_is_readable(ctx->proc, wmg_class, 64)) {
        wmg_class = ctx->prof.wmg_class_addr;
    }
    uint32_t wmg_ref = 0;
    if (!proc_read_u32(ctx->proc, wmg_class + (uint64_t)ctx->prof.wmg_sdefault_offset, &wmg_ref)) {
        return 0;
    }
    return (uint64_t)wmg_ref;
}

static int collect_windows(ArtContext *ctx, WindowEntry *wins, int max_wins) {
    uint64_t wmg = resolve_wmg_singleton(ctx);
    if (!wmg) return 0;
    uint64_t roots_list = 0;
    if (!art_read_field_ref(ctx, wmg, "mRoots", &roots_list) || !roots_list) return 0;

    uint64_t *roots = NULL;
    int32_t root_count = 0;
    if (!read_list_or_array(ctx, roots_list, &roots, &root_count)) return 0;

    int found = 0;
    for (int32_t i = 0; i < root_count && found < max_wins; i++) {
        uint64_t root = roots[i];
        if (!root) continue;
        uint64_t view = 0;
        if (!art_read_field_ref(ctx, root, "mView", &view) || !view) continue;

        WindowEntry *w = &wins[found++];
        memset(w, 0, sizeof(*w));
        w->root_obj = root;
        w->view_obj = view;
        w->display_id = -1;

        uint64_t disp = 0;
        if (art_read_field_ref(ctx, root, "mDisplay", &disp) && disp) {
            art_read_field_i32(ctx, disp, "mDisplayId", &w->display_id);
        }
        uint64_t win_frame = 0;
        if (art_read_field_ref(ctx, root, "mWinFrame", &win_frame) && win_frame) {
            art_read_field_i32(ctx, win_frame, "left", &w->win_left);
            art_read_field_i32(ctx, win_frame, "top", &w->win_top);
            art_read_field_i32(ctx, win_frame, "right", &w->win_right);
            art_read_field_i32(ctx, win_frame, "bottom", &w->win_bottom);
        }
        uint64_t attrs = 0;
        if (art_read_field_ref(ctx, root, "mWindowAttributes", &attrs) && attrs) {
            art_read_field_i32(ctx, attrs, "flags", &w->flags);
            w->is_secure = (w->flags & FLAG_SECURE_MASK) != 0;
            uint64_t title_obj = 0;
            if (art_read_field_ref(ctx, attrs, "mTitle", &title_obj) && title_obj) {
                art_read_char_sequence(ctx, title_obj, w->title, sizeof(w->title), 128);
            }
        }
    }
    free(roots);
    return found;
}

/* ---------------- 列表数据源穿透 ---------------- */

static bool is_ui_or_framework_item_class(const char *cls) {
    if (!cls) return false;
    return strstr(cls, "ViewHolder") != NULL ||
           strstr(cls, "Observer") != NULL ||
           strstr(cls, "Observable") != NULL ||
           strstr(cls, "LayoutManager") != NULL ||
           strstr(cls, "ItemDecoration") != NULL ||
           strstr(cls, "ItemAnimator") != NULL ||
           strstr(cls, "Drawable") != NULL ||
           strstr(cls, "Animator") != NULL ||
           strstr(cls, "LayoutParams") != NULL ||
           strstr(cls, "OnScrollListener") != NULL ||
           strstr(cls, "Runnable") != NULL ||
           strcmp(cls, "java.lang.Class") == 0 ||
           strncmp(cls, "android.view.", 13) == 0 ||
           strncmp(cls, "android.widget.", 15) == 0 ||
           strncmp(cls, "android.graphics.", 17) == 0;
}

static bool is_non_model_subobject_class(const char *cls) {
    if (!cls) return false;
    return strncmp(cls, "java.lang.", 10) == 0 ||
           strncmp(cls, "android.view.", 13) == 0 ||
           strncmp(cls, "android.widget.", 15) == 0 ||
           strncmp(cls, "android.content.", 16) == 0 ||
           strncmp(cls, "android.graphics.", 17) == 0 ||
           strncmp(cls, "android.os.", 11) == 0 ||
           strncmp(cls, "android.animation.", 18) == 0 ||
           strstr(cls, "LayoutManager") != NULL ||
           strstr(cls, "ItemAnimator") != NULL ||
           strstr(cls, "ItemDecoration") != NULL ||
           strstr(cls, "EdgeEffect") != NULL ||
           strstr(cls, "RecyclerView$Recycler") != NULL ||
           strstr(cls, "RecyclerView$State") != NULL ||
           strstr(cls, "RecycledViewPool") != NULL ||
           strstr(cls, "Observer") != NULL ||
           strstr(cls, "Observable") != NULL ||
           strstr(cls, "ViewHolder") != NULL;
}

static bool is_plausible_model_list(ArtContext *ctx, uint64_t list_obj, int *out_cnt) {
    uint64_t *items = NULL;
    int32_t len = 0;
    if (!read_list_or_array(ctx, list_obj, &items, &len)) return false;

    bool plausible = true;
    int32_t checked = 0;
    for (int32_t i = 0; i < len && checked < 4; i++) {
        if (items[i] == 0) continue;
        checked++;
        uint64_t ek = art_obj_klass(ctx->proc, items[i]);
        ClassMeta *ecm = ek ? art_get_class(ctx, ek) : NULL;
        if (ecm && ecm->class_name && is_ui_or_framework_item_class(ecm->class_name)) {
            plausible = false;
            break;
        }
        if (ek && art_class_is_subclass_of(ctx, ek, "android.view.View")) {
            plausible = false;
            break;
        }
    }
    free(items);
    if (!plausible) return false;
    if (out_cnt) *out_cnt = len;
    return true;
}

static int estimate_list_count(ArtContext *ctx, uint64_t list_obj) {
    int cnt = -1;
    if (is_plausible_model_list(ctx, list_obj, &cnt)) return cnt;
    return -1;
}

static bool is_likely_obfuscated_or_data_field(const FieldMeta *f) {
    if (!f || !f->name) return false;
    if (f->type_desc && f->type_desc[0] == '?') return true;
    size_t len = strlen(f->name);
    if (len <= 4) return true;
    return strstr(f->name, "Differ") != NULL || strstr(f->name, "differ") != NULL ||
           strstr(f->name, "Adapter") != NULL || strstr(f->name, "adapter") != NULL ||
           strstr(f->name, "Data") != NULL || strstr(f->name, "data") != NULL ||
           strstr(f->name, "Items") != NULL || strstr(f->name, "items") != NULL ||
           strstr(f->name, "List") != NULL || strstr(f->name, "list") != NULL ||
           strstr(f->name, "Model") != NULL || strstr(f->name, "model") != NULL ||
           strstr(f->name, "Feed") != NULL || strstr(f->name, "feed") != NULL ||
           strstr(f->name, "State") != NULL || strstr(f->name, "state") != NULL ||
           strstr(f->name, "Store") != NULL || strstr(f->name, "store") != NULL;
}

static uint64_t find_best_list_recursive(ArtContext *ctx, uint64_t adapter_obj, int depth,
                                          int *best_count, uint64_t *visited, size_t *visited_cnt) {
    if (!adapter_obj || depth > 2 || *visited_cnt >= 48 || proc_timed_out(ctx->proc)) return 0;
    for (size_t vi = 0; vi < *visited_cnt; vi++) {
        if (visited[vi] == adapter_obj) return 0;
    }
    visited[(*visited_cnt)++] = adapter_obj;

    int direct_cnt = -1;
    if (is_plausible_model_list(ctx, adapter_obj, &direct_cnt)) {
        *best_count = direct_cnt;
        return adapter_obj;
    }

    uint64_t k = art_obj_klass(ctx->proc, adapter_obj);
    if (!k) return 0;
    uint64_t best_list = 0;
    int best = -1;

    /* 常见 AsyncListDiffer 快捷路径：mDiffer.mReadOnlyList */
    uint64_t differ = 0;
    if (art_read_field_ref(ctx, adapter_obj, "mDiffer", &differ) && differ) {
        uint64_t ro_list = 0;
        if (art_read_field_ref(ctx, differ, "mReadOnlyList", &ro_list) && ro_list) {
            int cnt = -1;
            if (is_plausible_model_list(ctx, ro_list, &cnt) && cnt > best) {
                best = cnt;
                best_list = ro_list;
            }
        }
    }

    uint64_t cur = k;
    int sub_probes = 0;
    for (int hop = 0; hop < 8 && cur != 0 && !proc_timed_out(ctx->proc); hop++) {
        ClassMeta *cm = art_get_class(ctx, cur);
        if (!cm || !cm->class_name) break;
        if (strcmp(cm->class_name, "java.lang.Object") == 0 ||
            strncmp(cm->class_name, "android.", 8) == 0) {
            break;
        }
        ensure_ifields(ctx, cm);
        for (size_t i = 0; i < cm->ifield_count && !proc_timed_out(ctx->proc); i++) {
            const FieldMeta *f = &cm->ifields[i];
            if (!f->type_desc) continue;
            char td = f->type_desc[0];
            if (td != 'L' && td != '[' && td != '?') continue;
            uint32_t ref = 0;
            if (!proc_read_u32(ctx->proc, adapter_obj + f->offset, &ref) ||
                ref < 0x10000U || (ref & 7U) != 0) {
                continue;
            }
            uint64_t sub = (uint64_t)ref;
            uint64_t sk = art_obj_klass(ctx->proc, sub);
            if (!sk) continue;
            if (td == '?' && art_obj_klass(ctx->proc, sk) == 0) continue;

            int cnt = -1;
            if (is_plausible_model_list(ctx, sub, &cnt)) {
                if (cnt > best) {
                    best = cnt;
                    best_list = sub;
                }
                continue;
            }
            if (depth < 2 && sub_probes < 12 && is_likely_obfuscated_or_data_field(f)) {
                ClassMeta *scm = art_get_class(ctx, sk);
                if (!scm || !scm->class_name) continue;
                if (is_non_model_subobject_class(scm->class_name)) continue;
                if (art_class_is_subclass_of(ctx, sk, "android.view.View")) continue;
                sub_probes++;
                int sub_best = -1;
                uint64_t sub_list = find_best_list_recursive(ctx, sub, depth + 1, &sub_best, visited, visited_cnt);
                if (sub_list && sub_best > best) {
                    best = sub_best;
                    best_list = sub_list;
                }
            }
        }
        cur = cm->super_addr;
    }

    *best_count = best;
    return best_list;
}

static uint64_t find_best_list_in_adapter(ArtContext *ctx, uint64_t adapter_obj, int depth, int *best_count) {
    uint64_t visited[48];
    size_t visited_cnt = 0;
    return find_best_list_recursive(ctx, adapter_obj, depth, best_count, visited, &visited_cnt);
}

typedef struct {
    uint64_t view_ref;
    char view_class[128];
    uint64_t adapter_ref;
    char adapter_class[128];
    uint64_t data_list_ref;
    int32_t item_count;
} ListContainerInfo;

static bool is_plain_layout_class(const char *cls) {
    if (!cls) return false;
    return strcmp(cls, "android.widget.FrameLayout") == 0 ||
           strcmp(cls, "android.widget.LinearLayout") == 0 ||
           strcmp(cls, "android.widget.RelativeLayout") == 0 ||
           strcmp(cls, "androidx.constraintlayout.widget.ConstraintLayout") == 0 ||
           strcmp(cls, "com.android.internal.policy.DecorView") == 0 ||
           strstr(cls, "TextView") != NULL ||
           strstr(cls, "ImageView") != NULL ||
           strstr(cls, "Button") != NULL;
}

static bool probe_list_container(ArtContext *ctx, uint64_t view_obj, ListContainerInfo *out) {
    uint64_t k = art_obj_klass(ctx->proc, view_obj);
    ClassMeta *cm = k ? art_get_class(ctx, k) : NULL;
    if (!cm || !cm->class_name) return false;

    uint64_t adapter = 0;
    uint64_t best_list = 0;
    int best_cnt = -1;

    if (art_read_field_ref(ctx, view_obj, "mAdapter", &adapter) && adapter) {
        best_list = find_best_list_in_adapter(ctx, adapter, 0, &best_cnt);
    } else if (art_read_field_ref(ctx, view_obj, "adapter", &adapter) && adapter) {
        best_list = find_best_list_in_adapter(ctx, adapter, 0, &best_cnt);
    } else {
        adapter = 0;
        if (is_plain_layout_class(cm->class_name)) return false;
        int32_t children_cnt = 0;
        art_read_field_i32(ctx, view_obj, "mChildrenCount", &children_cnt);
        bool explicit_list_cls = (strstr(cm->class_name, "Recycler") != NULL ||
                                  strstr(cm->class_name, "ListView") != NULL ||
                                  strstr(cm->class_name, "GridView") != NULL ||
                                  strstr(cm->class_name, "ViewPager") != NULL);
        if (!explicit_list_cls && children_cnt < 2) return false;

        int min_accept_cnt = explicit_list_cls ? 1 : 2;
        uint64_t cur = k;
        int probed = 0;
        for (int hop = 0; hop < 6 && cur != 0 && !proc_timed_out(ctx->proc); hop++) {
            ClassMeta *hcm = art_get_class(ctx, cur);
            if (!hcm || !hcm->class_name) break;
            if (strcmp(hcm->class_name, "java.lang.Object") == 0 ||
                strcmp(hcm->class_name, "android.view.View") == 0 ||
                strcmp(hcm->class_name, "android.view.ViewGroup") == 0) {
                break;
            }
            ensure_ifields(ctx, hcm);
            for (size_t i = 0; i < hcm->ifield_count && probed < 20 && !proc_timed_out(ctx->proc); i++) {
                const FieldMeta *f = &hcm->ifields[i];
                if (!f->type_desc) continue;
                char td = f->type_desc[0];
                if (td != 'L' && td != '[' && td != '?') continue;
                uint32_t ref = 0;
                if (!proc_read_u32(ctx->proc, view_obj + f->offset, &ref) ||
                    ref < 0x10000U || (ref & 7U) != 0) {
                    continue;
                }
                uint64_t sub = (uint64_t)ref;
                uint64_t sk = art_obj_klass(ctx->proc, sub);
                if (!sk) continue;
                if (td == '?' && art_obj_klass(ctx->proc, sk) == 0) continue;
                ClassMeta *scm = art_get_class(ctx, sk);
                if (!scm || !scm->class_name) continue;
                if (is_non_model_subobject_class(scm->class_name)) continue;
                if (art_class_is_subclass_of(ctx, sk, "android.view.View")) continue;

                probed++;
                int cand_cnt = -1;
                uint64_t cand_list = find_best_list_in_adapter(ctx, sub, 0, &cand_cnt);
                if (cand_list && cand_cnt >= min_accept_cnt && cand_cnt > best_cnt) {
                    best_cnt = cand_cnt;
                    best_list = cand_list;
                    adapter = sub;
                }
            }
            cur = hcm->super_addr;
        }
        if (adapter == 0) return false;
    }

    memset(out, 0, sizeof(*out));
    out->view_ref = view_obj;
    snprintf(out->view_class, sizeof(out->view_class), "%s", cm->class_name);
    out->adapter_ref = adapter;
    uint64_t ak = art_obj_klass(ctx->proc, adapter);
    ClassMeta *acm = ak ? art_get_class(ctx, ak) : NULL;
    snprintf(out->adapter_class, sizeof(out->adapter_class), "%s",
             (acm && acm->class_name) ? acm->class_name : "<unknown>");
    out->data_list_ref = best_list;
    out->item_count = best_cnt;
    return true;
}

/* ---------------- mode = view_tree ---------------- */

typedef struct {
    JsonWriter *jw;
    int max_nodes;
    int emitted;
    bool include_gone;
    bool truncated;
    char query[128];
    ListContainerInfo containers[16];
    int container_count;
} TreeWalkState;

static bool is_password_textview(ArtContext *ctx, uint64_t view_obj) {
    int32_t input_type = 0;
    if (art_read_field_i32(ctx, view_obj, "mInputType", &input_type)) {
        int32_t var = input_type & 0x0FFF;
        /* TYPE_CLASS_TEXT | PASSWORD variants (0x81, 0x91, 0xE1) or NUMBER_PASSWORD (0x12) */
        if (var == 0x0081 || var == 0x0091 || var == 0x00E1 || var == 0x0012) {
            return true;
        }
    }
    uint64_t trans = 0;
    if (art_read_field_ref(ctx, view_obj, "mTransformation", &trans) && trans) {
        uint64_t tk = art_obj_klass(ctx->proc, trans);
        ClassMeta *tcm = tk ? art_get_class(ctx, tk) : NULL;
        if (tcm && tcm->class_name && strstr(tcm->class_name, "Password") != NULL) {
            return true;
        }
    }
    return false;
}

static void walk_view_node(ArtContext *ctx, TreeWalkState *st, uint64_t view_obj,
                           int parent_x, int parent_y, bool *array_first) {
    if (!view_obj || st->emitted >= st->max_nodes || proc_timed_out(ctx->proc)) {
        if (st->emitted >= st->max_nodes) st->truncated = true;
        return;
    }

    int32_t view_flags = 0;
    art_read_field_i32(ctx, view_obj, "mViewFlags", &view_flags);
    /* View.VISIBILITY_MASK = 0x0C, INVISIBLE = 0x04, GONE = 0x08 */
    int32_t vis = view_flags & 0x0C;
    if (vis == 0x08 && !st->include_gone) return;

    int32_t left = 0, top = 0, right = 0, bottom = 0, scroll_x = 0, scroll_y = 0, view_id = -1;
    art_read_field_i32(ctx, view_obj, "mLeft", &left);
    art_read_field_i32(ctx, view_obj, "mTop", &top);
    art_read_field_i32(ctx, view_obj, "mRight", &right);
    art_read_field_i32(ctx, view_obj, "mBottom", &bottom);
    art_read_field_i32(ctx, view_obj, "mScrollX", &scroll_x);
    art_read_field_i32(ctx, view_obj, "mScrollY", &scroll_y);
    art_read_field_i32(ctx, view_obj, "mID", &view_id);

    int abs_l = parent_x + left;
    int abs_t = parent_y + top;
    int abs_r = abs_l + (right - left);
    int abs_b = abs_t + (bottom - top);

    uint64_t k = art_obj_klass(ctx->proc, view_obj);
    ClassMeta *cm = k ? art_get_class(ctx, k) : NULL;
    const char *cls = (cm && cm->class_name) ? cm->class_name : "<unknown>";

    char text_buf[512] = {0};
    uint64_t text_ref = 0;
    if (art_read_field_ref(ctx, view_obj, "mText", &text_ref) && text_ref) {
        if (is_password_textview(ctx, view_obj)) {
            snprintf(text_buf, sizeof(text_buf), "[REDACTED_PASSWORD]");
        } else {
            art_read_char_sequence(ctx, text_ref, text_buf, sizeof(text_buf), 300);
        }
    }

    char desc_buf[256] = {0};
    uint64_t desc_ref = 0;
    if (art_read_field_ref(ctx, view_obj, "mContentDescription", &desc_ref) && desc_ref) {
        art_read_char_sequence(ctx, desc_ref, desc_buf, sizeof(desc_buf), 160);
    }

    ListContainerInfo lci;
    bool has_list = probe_list_container(ctx, view_obj, &lci);
    if (has_list && st->container_count < 16) {
        st->containers[st->container_count++] = lci;
    }

    bool visible = (vis == 0);
    bool clickable = (view_flags & 0x00004000) != 0; /* CLICKABLE */
    bool enabled = (view_flags & 0x00000020) == 0;   /* DISABLED = 0x20 */
    bool matches_query = (st->query[0] == '\0') ||
                         (strstr(text_buf, st->query) != NULL) ||
                         (strstr(desc_buf, st->query) != NULL) ||
                         (strstr(cls, st->query) != NULL);

    /* 只输出有语义/交互价值/匹配查询或容器的节点，节省大量模型上下文 */
    bool meaningful = matches_query &&
                      (text_buf[0] != '\0' || desc_buf[0] != '\0' || clickable || has_list || view_id > 0);
    if (st->query[0] == '\0' && (text_buf[0] != '\0' || desc_buf[0] != '\0' || clickable || has_list)) {
        meaningful = true;
    }

    if (meaningful) {
        if (!*array_first) jw_c(st->jw, ',');
        *array_first = false;
        st->emitted++;

        bool f = true;
        jw_c(st->jw, '{');
        jw_key(st->jw, &f, "ref"); jw_hex_ref(st->jw, view_obj);
        jw_key(st->jw, &f, "class"); jw_str(st->jw, cls);
        if (view_id != -1) {
            char id_hex[24];
            snprintf(id_hex, sizeof(id_hex), "0x%08x", (uint32_t)view_id);
            jw_key(st->jw, &f, "id"); jw_str(st->jw, id_hex);
        }
        jw_key(st->jw, &f, "bounds");
        jw_c(st->jw, '[');
        jw_i64(st->jw, abs_l); jw_c(st->jw, ',');
        jw_i64(st->jw, abs_t); jw_c(st->jw, ',');
        jw_i64(st->jw, abs_r); jw_c(st->jw, ',');
        jw_i64(st->jw, abs_b);
        jw_c(st->jw, ']');
        jw_key(st->jw, &f, "visible"); jw_bool(st->jw, visible);
        if (clickable) { jw_key(st->jw, &f, "clickable"); jw_bool(st->jw, true); }
        if (!enabled) { jw_key(st->jw, &f, "enabled"); jw_bool(st->jw, false); }
        if (text_buf[0]) { jw_key(st->jw, &f, "text"); jw_str(st->jw, text_buf); }
        if (desc_buf[0]) { jw_key(st->jw, &f, "desc"); jw_str(st->jw, desc_buf); }
        if (has_list) {
            jw_key(st->jw, &f, "list_info");
            bool lf = true;
            jw_c(st->jw, '{');
            jw_key(st->jw, &lf, "adapter_class"); jw_str(st->jw, lci.adapter_class);
            jw_key(st->jw, &lf, "adapter_ref"); jw_hex_ref(st->jw, lci.adapter_ref);
            if (lci.data_list_ref) {
                jw_key(st->jw, &lf, "data_list_ref"); jw_hex_ref(st->jw, lci.data_list_ref);
            }
            jw_key(st->jw, &lf, "item_count"); jw_i64(st->jw, lci.item_count);
            jw_c(st->jw, '}');
        }
        jw_c(st->jw, '}');
    }

    /* 递归子 View */
    uint64_t children_arr = 0;
    int32_t children_cnt = 0;
    if (art_read_field_ref(ctx, view_obj, "mChildren", &children_arr) && children_arr &&
        art_read_field_i32(ctx, view_obj, "mChildrenCount", &children_cnt) && children_cnt > 0) {
        uint64_t data_addr = 0;
        int32_t cap = 0;
        if (art_read_object_array_info(ctx, children_arr, &data_addr, &cap)) {
            if (children_cnt > cap) children_cnt = cap;
            if (children_cnt > 512) children_cnt = 512;
            uint32_t *crefs = (uint32_t *)malloc((size_t)children_cnt * sizeof(uint32_t));
            if (crefs && proc_read(ctx->proc, data_addr, crefs, (size_t)children_cnt * sizeof(uint32_t))) {
                int child_ox = abs_l - scroll_x;
                int child_oy = abs_t - scroll_y;
                for (int32_t i = 0; i < children_cnt && st->emitted < st->max_nodes; i++) {
                    if (crefs[i] != 0) {
                        walk_view_node(ctx, st, (uint64_t)crefs[i], child_ox, child_oy, array_first);
                    }
                }
            }
            free(crefs);
        }
    }
}

static int cmd_view_tree(pid_t pid, const char *req, const CalibrationProfile *prof) {
    int64_t display_id = -1, max_nodes = 120;
    bool allow_secure = false, include_gone = false;
    char query[128] = {0};
    json_get_i64(req, "display_id", &display_id);
    json_get_i64(req, "max_nodes", &max_nodes);
    json_get_bool(req, "allow_secure", &allow_secure);
    json_get_bool(req, "include_gone", &include_gone);
    json_get_string(req, "query", query, sizeof(query));
    if (max_nodes < 1) max_nodes = 1;
    if (max_nodes > 300) max_nodes = 300;

    char code[64] = {0}, msg[256] = {0};
    TargetProc proc;
    if (proc_open(&proc, pid, 4000, code, sizeof(code), msg, sizeof(msg)) != 0) {
        print_error_json(code, msg);
        return 1;
    }

    ArtContext ctx;
    art_ctx_init(&ctx, &proc, prof);
    WindowEntry wins[16];
    int win_cnt = collect_windows(&ctx, wins, 16);

    JsonWriter jw;
    jw_init(&jw);
    bool first = true;
    jw_c(&jw, '{');
    jw_key(&jw, &first, "ok"); jw_bool(&jw, true);
    jw_key(&jw, &first, "backend"); jw_str(&jw, "art_memory_read_only");
    jw_key(&jw, &first, "pid"); jw_i64(&jw, (int64_t)pid);

    TreeWalkState st;
    memset(&st, 0, sizeof(st));
    st.jw = &jw;
    st.max_nodes = (int)max_nodes;
    st.include_gone = include_gone;
    snprintf(st.query, sizeof(st.query), "%s", query);

    bool secure_blocked = false;
    jw_key(&jw, &first, "windows");
    jw_c(&jw, '[');
    bool wf = true;
    for (int i = 0; i < win_cnt; i++) {
        if (display_id >= 0 && wins[i].display_id != (int32_t)display_id) continue;
        if (!wf) jw_c(&jw, ',');
        wf = false;
        bool f = true;
        jw_c(&jw, '{');
        jw_key(&jw, &f, "title"); jw_str(&jw, wins[i].title);
        jw_key(&jw, &f, "display_id"); jw_i64(&jw, wins[i].display_id);
        jw_key(&jw, &f, "secure"); jw_bool(&jw, wins[i].is_secure);
        jw_key(&jw, &f, "bounds");
        jw_c(&jw, '[');
        jw_i64(&jw, wins[i].win_left); jw_c(&jw, ',');
        jw_i64(&jw, wins[i].win_top); jw_c(&jw, ',');
        jw_i64(&jw, wins[i].win_right); jw_c(&jw, ',');
        jw_i64(&jw, wins[i].win_bottom);
        jw_c(&jw, ']');
        if (wins[i].is_secure && !allow_secure) {
            secure_blocked = true;
            jw_key(&jw, &f, "skipped"); jw_bool(&jw, true);
        }
        jw_c(&jw, '}');
    }
    jw_c(&jw, ']');

    jw_key(&jw, &first, "nodes");
    jw_c(&jw, '[');
    bool nf = true;
    for (int i = win_cnt - 1; i >= 0 && st.emitted < st.max_nodes; i--) {
        if (display_id >= 0 && wins[i].display_id != (int32_t)display_id) continue;
        if (wins[i].is_secure && !allow_secure) continue;
        walk_view_node(&ctx, &st, wins[i].view_obj, wins[i].win_left, wins[i].win_top, &nf);
    }
    jw_c(&jw, ']');

    jw_key(&jw, &first, "list_containers");
    jw_c(&jw, '[');
    for (int i = 0; i < st.container_count; i++) {
        if (i > 0) jw_c(&jw, ',');
        bool lf = true;
        jw_c(&jw, '{');
        jw_key(&jw, &lf, "view_ref"); jw_hex_ref(&jw, st.containers[i].view_ref);
        jw_key(&jw, &lf, "view_class"); jw_str(&jw, st.containers[i].view_class);
        jw_key(&jw, &lf, "adapter_class"); jw_str(&jw, st.containers[i].adapter_class);
        jw_key(&jw, &lf, "adapter_ref"); jw_hex_ref(&jw, st.containers[i].adapter_ref);
        if (st.containers[i].data_list_ref) {
            jw_key(&jw, &lf, "data_list_ref"); jw_hex_ref(&jw, st.containers[i].data_list_ref);
        }
        jw_key(&jw, &lf, "item_count"); jw_i64(&jw, st.containers[i].item_count);
        jw_c(&jw, '}');
    }
    jw_c(&jw, ']');

    jw_key(&jw, &first, "node_count"); jw_i64(&jw, st.emitted);
    jw_key(&jw, &first, "truncated"); jw_bool(&jw, st.truncated);
    jw_key(&jw, &first, "secure_blocked"); jw_bool(&jw, secure_blocked);
    jw_c(&jw, '}');

    if (!jw.error && jw.buf) puts(jw.buf);
    jw_free(&jw);
    art_ctx_free(&ctx);
    proc_close(&proc);
    return 0;
}

/* ---------------- mode = extract_list ---------------- */

static void collect_best_list_from_tree(ArtContext *ctx, uint64_t view_obj, ListContainerInfo *best, int depth) {
    if (!view_obj || depth > 20 || proc_timed_out(ctx->proc)) return;
    ListContainerInfo lci;
    if (probe_list_container(ctx, view_obj, &lci)) {
        if (lci.item_count > best->item_count || best->view_ref == 0) {
            *best = lci;
        }
    }
    uint64_t children_arr = 0;
    int32_t children_cnt = 0;
    if (art_read_field_ref(ctx, view_obj, "mChildren", &children_arr) && children_arr &&
        art_read_field_i32(ctx, view_obj, "mChildrenCount", &children_cnt) && children_cnt > 0) {
        uint64_t data_addr = 0;
        int32_t cap = 0;
        if (art_read_object_array_info(ctx, children_arr, &data_addr, &cap)) {
            if (children_cnt > cap) children_cnt = cap;
            if (children_cnt > 256) children_cnt = 256;
            uint32_t *crefs = (uint32_t *)malloc((size_t)children_cnt * sizeof(uint32_t));
            if (crefs && proc_read(ctx->proc, data_addr, crefs, (size_t)children_cnt * sizeof(uint32_t))) {
                for (int32_t i = 0; i < children_cnt; i++) {
                    if (crefs[i]) collect_best_list_from_tree(ctx, (uint64_t)crefs[i], best, depth + 1);
                }
            }
            free(crefs);
        }
    }
}

static void collect_child_texts(ArtContext *ctx, uint64_t view_obj, JsonWriter *jw,
                                bool *first_text, int *count, int depth) {
    if (!view_obj || depth > 8 || *count >= 24 || proc_timed_out(ctx->proc)) return;
    uint64_t text_ref = 0;
    if (art_read_field_ref(ctx, view_obj, "mText", &text_ref) && text_ref) {
        if (!is_password_textview(ctx, view_obj)) {
            char tbuf[256] = {0};
            if (art_read_char_sequence(ctx, text_ref, tbuf, sizeof(tbuf), 200) && tbuf[0]) {
                if (!*first_text) jw_c(jw, ',');
                *first_text = false;
                jw_str(jw, tbuf);
                (*count)++;
            }
        }
    }
    uint64_t children_arr = 0;
    int32_t children_cnt = 0;
    if (art_read_field_ref(ctx, view_obj, "mChildren", &children_arr) && children_arr &&
        art_read_field_i32(ctx, view_obj, "mChildrenCount", &children_cnt) && children_cnt > 0) {
        uint64_t data_addr = 0;
        int32_t cap = 0;
        if (art_read_object_array_info(ctx, children_arr, &data_addr, &cap)) {
            if (children_cnt > cap) children_cnt = cap;
            if (children_cnt > 64) children_cnt = 64;
            uint32_t *crefs = (uint32_t *)malloc((size_t)children_cnt * sizeof(uint32_t));
            if (crefs && proc_read(ctx->proc, data_addr, crefs, (size_t)children_cnt * sizeof(uint32_t))) {
                for (int32_t i = 0; i < children_cnt && *count < 24; i++) {
                    if (crefs[i]) collect_child_texts(ctx, (uint64_t)crefs[i], jw, first_text, count, depth + 1);
                }
            }
            free(crefs);
        }
    }
}

static bool emit_bound_views_fallback(ArtContext *ctx, uint64_t container_view, const ListContainerInfo *best,
                                      int64_t offset, int64_t limit) {
    uint64_t children_arr = 0;
    int32_t children_cnt = 0;
    if (!container_view ||
        !art_read_field_ref(ctx, container_view, "mChildren", &children_arr) || !children_arr ||
        !art_read_field_i32(ctx, container_view, "mChildrenCount", &children_cnt) || children_cnt <= 0) {
        return false;
    }
    uint64_t data_addr = 0;
    int32_t cap = 0;
    if (!art_read_object_array_info(ctx, children_arr, &data_addr, &cap)) return false;
    if (children_cnt > cap) children_cnt = cap;
    if (children_cnt > 128) children_cnt = 128;

    uint32_t *crefs = (uint32_t *)malloc((size_t)children_cnt * sizeof(uint32_t));
    if (!crefs || !proc_read(ctx->proc, data_addr, crefs, (size_t)children_cnt * sizeof(uint32_t))) {
        free(crefs);
        return false;
    }

    JsonWriter jw;
    jw_init(&jw);
    bool first = true;
    jw_c(&jw, '{');
    jw_key(&jw, &first, "ok"); jw_bool(&jw, true);
    jw_key(&jw, &first, "backend"); jw_str(&jw, "art_memory_read_only");
    jw_key(&jw, &first, "source"); jw_str(&jw, "bound_views");
    jw_key(&jw, &first, "view_ref"); jw_hex_ref(&jw, container_view);
    if (best->view_class[0]) { jw_key(&jw, &first, "view_class"); jw_str(&jw, best->view_class); }
    if (best->adapter_class[0]) { jw_key(&jw, &first, "adapter_class"); jw_str(&jw, best->adapter_class); }
    jw_key(&jw, &first, "total_count"); jw_i64(&jw, children_cnt);
    jw_key(&jw, &first, "offset"); jw_i64(&jw, offset);
    jw_key(&jw, &first, "items");
    jw_c(&jw, '[');

    int32_t start = (offset < children_cnt) ? (int32_t)offset : children_cnt;
    int32_t end = (start + (int32_t)limit < children_cnt) ? (start + (int32_t)limit) : children_cnt;
    int32_t emitted = 0;
    for (int32_t i = start; i < end; i++) {
        if (!crefs[i]) continue;
        if (emitted > 0) jw_c(&jw, ',');
        emitted++;
        bool itf = true;
        jw_c(&jw, '{');
        jw_key(&jw, &itf, "index"); jw_i64(&jw, i);
        jw_key(&jw, &itf, "view_ref"); jw_hex_ref(&jw, (uint64_t)crefs[i]);
        jw_key(&jw, &itf, "texts");
        jw_c(&jw, '[');
        bool tf = true;
        int tcnt = 0;
        collect_child_texts(ctx, (uint64_t)crefs[i], &jw, &tf, &tcnt, 0);
        jw_c(&jw, ']');
        jw_c(&jw, '}');
    }
    jw_c(&jw, ']');
    jw_key(&jw, &first, "returned_count"); jw_i64(&jw, emitted);
    jw_key(&jw, &first, "has_more"); jw_bool(&jw, end < children_cnt);
    jw_c(&jw, '}');

    if (!jw.error && jw.buf) puts(jw.buf);
    jw_free(&jw);
    free(crefs);
    return true;
}

static int cmd_extract_list(pid_t pid, const char *req, const CalibrationProfile *prof) {
    char ref_str[64] = {0};
    int64_t display_id = -1, offset = 0, limit = 20, max_depth = 2;
    bool allow_secure = false, redact_sensitive = true;
    json_get_string(req, "target_ref", ref_str, sizeof(ref_str));
    json_get_i64(req, "display_id", &display_id);
    json_get_i64(req, "offset", &offset);
    json_get_i64(req, "limit", &limit);
    json_get_i64(req, "max_depth", &max_depth);
    json_get_bool(req, "allow_secure", &allow_secure);
    json_get_bool(req, "redact_sensitive", &redact_sensitive);
    if (offset < 0) offset = 0;
    if (limit < 1) limit = 1;
    if (limit > 50) limit = 50;
    if (max_depth < 1) max_depth = 1;
    if (max_depth > 4) max_depth = 4;

    char code[64] = {0}, msg[256] = {0};
    TargetProc proc;
    if (proc_open(&proc, pid, 4500, code, sizeof(code), msg, sizeof(msg)) != 0) {
        print_error_json(code, msg);
        return 1;
    }

    ArtContext ctx;
    art_ctx_init(&ctx, &proc, prof);

    uint64_t target_obj = parse_hex_ref(ref_str);
    uint64_t list_obj = 0;
    ListContainerInfo best;
    memset(&best, 0, sizeof(best));
    best.item_count = -1;

    if (target_obj != 0) {
        int direct_cnt = estimate_list_count(&ctx, target_obj);
        if (direct_cnt >= 0) {
            list_obj = target_obj;
            best.data_list_ref = target_obj;
            best.item_count = direct_cnt;
        } else if (probe_list_container(&ctx, target_obj, &best)) {
            list_obj = best.data_list_ref;
        } else {
            int cnt = -1;
            list_obj = find_best_list_in_adapter(&ctx, target_obj, 0, &cnt);
            best.adapter_ref = target_obj;
            best.data_list_ref = list_obj;
            best.item_count = cnt;
        }
    } else {
        WindowEntry wins[16];
        int win_cnt = collect_windows(&ctx, wins, 16);
        for (int i = win_cnt - 1; i >= 0; i--) {
            if (display_id >= 0 && wins[i].display_id != (int32_t)display_id) continue;
            if (wins[i].is_secure && !allow_secure) continue;
            collect_best_list_from_tree(&ctx, wins[i].view_obj, &best, 0);
        }
        list_obj = best.data_list_ref;
    }

    uint64_t *items = NULL;
    int32_t total = 0;
    if (list_obj == 0 || !read_list_or_array(&ctx, list_obj, &items, &total)) {
        free(items);
        if (best.view_ref != 0 && emit_bound_views_fallback(&ctx, best.view_ref, &best, offset, limit)) {
            art_ctx_free(&ctx);
            proc_close(&proc);
            return 0;
        }
        art_ctx_free(&ctx);
        proc_close(&proc);
        print_error_json("LIST_NOT_FOUND", "No extractable RecyclerView/ListView data list found in target window");
        return 1;
    }

    JsonWriter jw;
    jw_init(&jw);
    bool first = true;
    jw_c(&jw, '{');
    jw_key(&jw, &first, "ok"); jw_bool(&jw, true);
    jw_key(&jw, &first, "backend"); jw_str(&jw, "art_memory_read_only");
    jw_key(&jw, &first, "source"); jw_str(&jw, "adapter_data_list");
    if (best.view_ref) { jw_key(&jw, &first, "view_ref"); jw_hex_ref(&jw, best.view_ref); }
    if (best.view_class[0]) { jw_key(&jw, &first, "view_class"); jw_str(&jw, best.view_class); }
    if (best.adapter_class[0]) { jw_key(&jw, &first, "adapter_class"); jw_str(&jw, best.adapter_class); }
    jw_key(&jw, &first, "data_list_ref"); jw_hex_ref(&jw, list_obj);
    jw_key(&jw, &first, "total_count"); jw_i64(&jw, total);
    jw_key(&jw, &first, "offset"); jw_i64(&jw, offset);
    jw_key(&jw, &first, "items");
    jw_c(&jw, '[');

    int32_t start = (offset < total) ? (int32_t)offset : total;
    int32_t end = (start + (int32_t)limit < total) ? (start + (int32_t)limit) : total;
    for (int32_t i = start; i < end && !proc_timed_out(&proc); i++) {
        if (i > start) jw_c(&jw, ',');
        emit_java_value(&ctx, &jw, items[i], NULL, 0, (int)max_depth, redact_sensitive, 16);
    }
    jw_c(&jw, ']');
    jw_key(&jw, &first, "returned_count"); jw_i64(&jw, end - start);
    jw_key(&jw, &first, "has_more"); jw_bool(&jw, end < total);
    jw_c(&jw, '}');

    if (!jw.error && jw.buf) puts(jw.buf);
    jw_free(&jw);
    free(items);
    art_ctx_free(&ctx);
    proc_close(&proc);
    return 0;
}

/* ---------------- mode = inspect_object ---------------- */

static int cmd_inspect_object(pid_t pid, const char *req, const CalibrationProfile *prof) {
    char ref_str[64] = {0};
    int64_t offset = 0, limit = 25, max_depth = 2;
    bool redact_sensitive = true;
    json_get_string(req, "target_ref", ref_str, sizeof(ref_str));
    json_get_i64(req, "offset", &offset);
    json_get_i64(req, "limit", &limit);
    json_get_i64(req, "max_depth", &max_depth);
    json_get_bool(req, "redact_sensitive", &redact_sensitive);
    if (offset < 0) offset = 0;
    if (limit < 1) limit = 1;
    if (limit > 50) limit = 50;
    if (max_depth < 1) max_depth = 1;
    if (max_depth > 4) max_depth = 4;

    uint64_t target_obj = parse_hex_ref(ref_str);
    if (!target_obj) {
        print_error_json("INVALID_ARGUMENT", "inspect_object requires valid hex target_ref");
        return 1;
    }

    char code[64] = {0}, msg[256] = {0};
    TargetProc proc;
    if (proc_open(&proc, pid, 3500, code, sizeof(code), msg, sizeof(msg)) != 0) {
        print_error_json(code, msg);
        return 1;
    }

    ArtContext ctx;
    art_ctx_init(&ctx, &proc, prof);
    if (!art_obj_klass(&proc, target_obj)) {
        art_ctx_free(&ctx);
        proc_close(&proc);
        print_error_json("INVALID_OBJECT_REF", "Target address is no longer a valid ART object (possibly GC moved)");
        return 1;
    }

    JsonWriter jw;
    jw_init(&jw);
    bool first = true;
    jw_c(&jw, '{');
    jw_key(&jw, &first, "ok"); jw_bool(&jw, true);
    jw_key(&jw, &first, "backend"); jw_str(&jw, "art_memory_read_only");
    jw_key(&jw, &first, "ref"); jw_hex_ref(&jw, target_obj);

    uint64_t *items = NULL;
    int32_t total = 0;
    if (read_list_or_array(&ctx, target_obj, &items, &total)) {
        jw_key(&jw, &first, "kind"); jw_str(&jw, "collection");
        jw_key(&jw, &first, "total_count"); jw_i64(&jw, total);
        jw_key(&jw, &first, "offset"); jw_i64(&jw, offset);
        jw_key(&jw, &first, "items");
        jw_c(&jw, '[');
        int32_t start = (offset < total) ? (int32_t)offset : total;
        int32_t end = (start + (int32_t)limit < total) ? (start + (int32_t)limit) : total;
        for (int32_t i = start; i < end; i++) {
            if (i > start) jw_c(&jw, ',');
            emit_java_value(&ctx, &jw, items[i], NULL, 0, (int)max_depth, redact_sensitive, 16);
        }
        jw_c(&jw, ']');
        free(items);
    } else {
        jw_key(&jw, &first, "kind"); jw_str(&jw, "object");
        jw_key(&jw, &first, "value");
        emit_java_value(&ctx, &jw, target_obj, NULL, 0, (int)max_depth, redact_sensitive, (int)limit);
    }
    jw_c(&jw, '}');
    if (!jw.error && jw.buf) puts(jw.buf);
    jw_free(&jw);
    art_ctx_free(&ctx);
    proc_close(&proc);
    return 0;
}

/* ---------------- mode = find_instances ---------------- */

static bool strcasestr_ascii(const char *hay, const char *needle) {
    if (!hay || !needle || !*needle) return false;
    size_t nl = strlen(needle);
    for (; *hay; hay++) {
        size_t i = 0;
        while (i < nl && hay[i] &&
               tolower((unsigned char)hay[i]) == tolower((unsigned char)needle[i])) {
            i++;
        }
        if (i == nl) return true;
    }
    return false;
}

static int cmd_find_instances(pid_t pid, const char *req, const CalibrationProfile *prof) {
    char query[192] = {0};
    int64_t limit = 20;
    bool redact_sensitive = true;
    json_get_string(req, "class_query", query, sizeof(query));
    json_get_i64(req, "limit", &limit);
    json_get_bool(req, "redact_sensitive", &redact_sensitive);
    if (!query[0]) {
        print_error_json("INVALID_ARGUMENT", "find_instances requires class_query");
        return 1;
    }
    if (limit < 1) limit = 1;
    if (limit > 50) limit = 50;

    char code[64] = {0}, msg[256] = {0};
    TargetProc proc;
    if (proc_open(&proc, pid, 2800, code, sizeof(code), msg, sizeof(msg)) != 0) {
        print_error_json(code, msg);
        return 1;
    }

    ArtContext ctx;
    art_ctx_init(&ctx, &proc, prof);

    JsonWriter jw;
    jw_init(&jw);
    bool first = true;
    jw_c(&jw, '{');
    jw_key(&jw, &first, "ok"); jw_bool(&jw, true);
    jw_key(&jw, &first, "backend"); jw_str(&jw, "art_memory_read_only");
    jw_key(&jw, &first, "class_query"); jw_str(&jw, query);
    jw_key(&jw, &first, "instances");
    jw_c(&jw, '[');

    int matched = 0;
    bool mf = true;
    uint64_t scanned_bytes = 0;
    const uint64_t MAX_SCAN_BYTES = 128ULL * 1024ULL * 1024ULL;

    uint8_t page_buf[PAGE_SIZE_BYTES];
    uint64_t pm_entries[256];

    for (size_t ri = 0; ri < proc.region_count && matched < limit &&
         !proc_timed_out(&proc) && scanned_bytes < MAX_SCAN_BYTES; ri++) {
        const MemRegion *r = &proc.regions[ri];
        if (!r->is_dalvik_heap) continue;
        if (strstr(r->name, "large object") != NULL) continue;

        uint64_t addr = r->start & INSPECT_PAGE_MASK;
        while (addr < r->end && matched < limit &&
               !proc_timed_out(&proc) && scanned_bytes < MAX_SCAN_BYTES) {
            size_t total_pages = (size_t)((r->end - addr + PAGE_SIZE_BYTES - 1) / PAGE_SIZE_BYTES);
            if (total_pages > 256) total_pages = 256;
            size_t pm_cnt = proc_read_pagemap_batch(&proc, addr, total_pages, pm_entries);

            for (size_t pi = 0; pi < total_pages && matched < limit &&
                 !proc_timed_out(&proc) && scanned_bytes < MAX_SCAN_BYTES; pi++) {
                uint64_t page_addr = addr + (uint64_t)pi * PAGE_SIZE_BYTES;
                if (pm_cnt > pi && (pm_entries[pi] & ((1ULL << 63) | (1ULL << 62))) == 0) {
                    continue;
                }
                size_t to_read = PAGE_SIZE_BYTES;
                if (page_addr + to_read > r->end) to_read = (size_t)(r->end - page_addr);
                if (proc_raw_read(&proc, page_addr, page_buf, to_read) != (ssize_t)to_read) continue;
                scanned_bytes += to_read;

                for (size_t off = 0; off + 16 <= to_read && matched < limit; off += 8) {
                    uint32_t k_ref = 0;
                    memcpy(&k_ref, page_buf + off, 4);
                    if (k_ref < 0x10000U || (k_ref & 7U) != 0) continue;
                    if (!proc_is_readable(&proc, (uint64_t)k_ref, 64)) continue;
                    uint32_t mk = 0;
                    if (!proc_read_u32(&proc, (uint64_t)k_ref, &mk) || mk < 0x10000U || (mk & 7U) != 0) continue;

                    ClassMeta *cm = art_get_class(&ctx, (uint64_t)k_ref);
                    if (!cm || !cm->class_name) continue;
                    if (!strcasestr_ascii(cm->class_name, query)) continue;

                    if (!mf) jw_c(&jw, ',');
                    mf = false;
                    matched++;
                    emit_java_value(&ctx, &jw, page_addr + off, NULL, 0, 1, redact_sensitive, 8);
                }
            }
            addr += (uint64_t)total_pages * PAGE_SIZE_BYTES;
        }
    }

    jw_c(&jw, ']');
    jw_key(&jw, &first, "matched_count"); jw_i64(&jw, matched);
    jw_key(&jw, &first, "scanned_mb"); jw_i64(&jw, (int64_t)(scanned_bytes / (1024ULL * 1024ULL)));
    jw_key(&jw, &first, "timed_out"); jw_bool(&jw, proc_timed_out(&proc));
    jw_c(&jw, '}');

    if (!jw.error && jw.buf) puts(jw.buf);
    jw_free(&jw);
    art_ctx_free(&ctx);
    proc_close(&proc);
    return 0;
}

/* ---------------- main ---------------- */

static char *read_stdin_all(size_t *out_len) {
    size_t cap = 4096, len = 0;
    char *buf = (char *)malloc(cap);
    if (!buf) return NULL;
    size_t n = 0;
    while ((n = fread(buf + len, 1, cap - len - 1, stdin)) > 0) {
        len += n;
        if (len + 1 >= cap) {
            if (cap >= 2 * 1024 * 1024) break;
            cap *= 2;
            char *nb = (char *)realloc(buf, cap);
            if (!nb) { free(buf); return NULL; }
            buf = nb;
        }
    }
    buf[len] = '\0';
    if (out_len) *out_len = len;
    return buf;
}

int main(int argc, char **argv) {
    (void)argc;
    (void)argv;
    size_t req_len = 0;
    char *req = read_stdin_all(&req_len);
    if (!req || req_len == 0) {
        free(req);
        print_error_json("INVALID_ARGUMENT", "Expected JSON request on stdin");
        return 1;
    }

    char mode[64] = {0};
    int64_t pid_val = 0;
    if (!json_get_string(req, "mode", mode, sizeof(mode)) || !json_get_i64(req, "pid", &pid_val) || pid_val <= 0) {
        free(req);
        print_error_json("INVALID_ARGUMENT", "Request requires mode and positive pid");
        return 1;
    }

    if (strcmp(mode, "calibrate") == 0) {
        int rc = cmd_calibrate((pid_t)pid_val);
        free(req);
        return rc;
    }

    CalibrationProfile prof;
    const char *prof_obj = json_find_in_object(req, "profile");
    char *prof_file_text = NULL;
    if (!prof_obj || *prof_obj != '{') {
        char prof_path[512] = {0};
        if (json_get_string(req, "profile_path", prof_path, sizeof(prof_path))) {
            prof_file_text = read_file_text(prof_path, NULL);
            if (prof_file_text) {
                const char *inner = json_find_in_object(prof_file_text, "profile");
                prof_obj = (inner && *inner == '{') ? inner : prof_file_text;
            }
        }
    }

    if (!load_profile_from_json(prof_obj, &prof)) {
        free(prof_file_text);
        free(req);
        print_error_json("PROFILE_REQUIRED", "Valid calibration profile is required");
        return 1;
    }

    int rc = 1;
    if (strcmp(mode, "view_tree") == 0) {
        rc = cmd_view_tree((pid_t)pid_val, req, &prof);
    } else if (strcmp(mode, "extract_list") == 0) {
        rc = cmd_extract_list((pid_t)pid_val, req, &prof);
    } else if (strcmp(mode, "inspect_object") == 0) {
        rc = cmd_inspect_object((pid_t)pid_val, req, &prof);
    } else if (strcmp(mode, "find_instances") == 0) {
        rc = cmd_find_instances((pid_t)pid_val, req, &prof);
    } else {
        print_error_json("UNKNOWN_MODE", mode);
    }

    free(prof_file_text);
    free(req);
    return rc;
}
