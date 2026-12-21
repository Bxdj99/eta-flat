#ifndef ETA_INSPECT_COMMON_H
#define ETA_INSPECT_COMMON_H

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#ifndef __NR_process_vm_readv
#define __NR_process_vm_readv 270
#endif

typedef struct {
    uint64_t start;
    uint64_t end;
    char perms[8];
    char name[128];
    bool is_dalvik_heap;
    bool is_boot_image;
} MemRegion;

#define PAGE_SHIFT 12
#define PAGE_SIZE_BYTES 4096U
#define INSPECT_PAGE_MASK (~((uint64_t)PAGE_SIZE_BYTES - 1ULL))
#define PAGE_CACHE_SLOTS 256U

typedef struct {
    uint64_t tag_page;
    bool valid;
    uint8_t data[PAGE_SIZE_BYTES];
} PageCacheSlot;

typedef struct {
    pid_t pid;
    int mem_fd;
    int pagemap_fd;
    bool pagemap_unavailable;
    bool vm_readv_disabled;
    MemRegion *regions;
    size_t region_count;
    size_t region_cap;
    uint64_t boot_image_base;
    PageCacheSlot cache[PAGE_CACHE_SLOTS];
    uint64_t deadline_ms;
    uint64_t bytes_read;
} TargetProc;

static inline uint64_t now_monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

static inline bool proc_timed_out(const TargetProc *p) {
    return p->deadline_ms > 0 && now_monotonic_ms() >= p->deadline_ms;
}

static inline void proc_cache_invalidate(TargetProc *p) {
    for (size_t i = 0; i < PAGE_CACHE_SLOTS; i++) {
        p->cache[i].valid = false;
    }
}

static inline uint64_t untag_addr(uint64_t addr) {
    return addr & 0x00FFFFFFFFFFFFFFULL;
}

static inline bool proc_is_readable(const TargetProc *p, uint64_t addr, size_t size) {
    addr = untag_addr(addr);
    if (addr < 0x10000ULL || size == 0 || addr + size < addr) return false;
    uint64_t end = addr + size;
    size_t lo = 0, hi = p->region_count;
    while (lo < hi) {
        size_t mid = lo + (hi - lo) / 2;
        if (p->regions[mid].end <= addr) {
            lo = mid + 1;
        } else {
            hi = mid;
        }
    }
    if (lo < p->region_count) {
        const MemRegion *r = &p->regions[lo];
        if (addr >= r->start && end <= r->end) return true;
    }
    return false;
}

static bool should_skip_map_name(const char *name) {
    if (!name || !name[0]) return false;
    if (strstr(name, "dalvik") != NULL || strstr(name, "art") != NULL ||
        strstr(name, "boot") != NULL || strstr(name, ".dex") != NULL ||
        strstr(name, ".vdex") != NULL || strstr(name, ".odex") != NULL ||
        strstr(name, ".apk") != NULL) {
        return false;
    }
    if (strcmp(name, "[vvar]") == 0 || strcmp(name, "[vdso]") == 0 || strcmp(name, "[vectors]") == 0) {
        return true;
    }
    if (strncmp(name, "/dev/kgsl", 9) == 0 || strncmp(name, "/dev/binder", 11) == 0 ||
        strncmp(name, "/dev/hwbinder", 13) == 0 || strncmp(name, "/dev/vndbinder", 14) == 0 ||
        strncmp(name, "/dev/mali", 9) == 0 || strncmp(name, "/dev/ion", 8) == 0 ||
        strncmp(name, "/dev/dma_heap", 13) == 0 || strncmp(name, "/dev/dri", 8) == 0 ||
        strncmp(name, "/dev/video", 10) == 0 || strcmp(name, "/dev/null") == 0 ||
        strcmp(name, "/dev/zero") == 0) {
        return true;
    }
    if (strstr(name, "kgsl") != NULL || strstr(name, "dmabuf") != NULL || strstr(name, "mali") != NULL) {
        return true;
    }
    return false;
}

static bool is_dalvik_heap_name(const char *name) {
    if (!name || !name[0]) return false;
    return strstr(name, "dalvik-main") != NULL ||
           strstr(name, "dalvik-alloc") != NULL ||
           strstr(name, "dalvik-region") != NULL ||
           strstr(name, "dalvik-non moving") != NULL ||
           strstr(name, "dalvik-bump") != NULL ||
           strstr(name, "dalvik-mark") != NULL ||
           strstr(name, "dalvik-compact") != NULL ||
           strstr(name, "dalvik-zygote") != NULL ||
           strstr(name, "dalvik-free") != NULL ||
           strstr(name, "dalvik-large object") != NULL ||
           strstr(name, "art-heap") != NULL;
}

static bool is_boot_image_name(const char *name) {
    if (!name || !name[0]) return false;
    return strstr(name, "boot-framework.art") != NULL ||
           strstr(name, "boot.art") != NULL ||
           strstr(name, "dalvik-boot-image") != NULL;
}

static int proc_check_arm64(pid_t pid, char *err_code, size_t err_code_sz, char *err_msg, size_t err_msg_sz) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/exe", (int)pid);
    int fd = open(path, O_RDONLY);
    if (fd < 0) {
        snprintf(err_code, err_code_sz, "PROCESS_NOT_FOUND");
        snprintf(err_msg, err_msg_sz, "Cannot open %s: %s", path, strerror(errno));
        return -1;
    }
    uint8_t ehdr[20];
    ssize_t n = read(fd, ehdr, sizeof(ehdr));
    close(fd);
    if (n < (ssize_t)sizeof(ehdr)) {
        snprintf(err_code, err_code_sz, "PROCESS_READ_ERROR");
        snprintf(err_msg, err_msg_sz, "Failed to read ELF header of pid %d", (int)pid);
        return -1;
    }
    if (ehdr[0] != 0x7f || ehdr[1] != 'E' || ehdr[2] != 'L' || ehdr[3] != 'F') {
        snprintf(err_code, err_code_sz, "UNSUPPORTED_ARCH");
        snprintf(err_msg, err_msg_sz, "Target executable is not a valid ELF binary");
        return -1;
    }
    uint8_t ei_class = ehdr[4];
    uint16_t e_machine = (uint16_t)ehdr[18] | ((uint16_t)ehdr[19] << 8);
    if (ei_class != 2 || e_machine != 183) {
        snprintf(err_code, err_code_sz, "UNSUPPORTED_ARCH");
        snprintf(err_msg, err_msg_sz, "Target process is not arm64-v8a (ei_class=%u, machine=%u)", ei_class, e_machine);
        return -1;
    }
    return 0;
}

static int proc_load_maps(TargetProc *p) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/maps", (int)p->pid);
    FILE *fp = fopen(path, "r");
    if (!fp) return -1;

    char line[512];
    while (fgets(line, sizeof(line), fp)) {
        uint64_t start = 0, end = 0;
        char perms[8] = {0};
        char name[128] = {0};
        int off_idx = 0;
        if (sscanf(line, "%" SCNx64 "-%" SCNx64 " %7s %*x %*x:%*x %*u %n", &start, &end, perms, &off_idx) < 3) {
            continue;
        }
        if (perms[0] != 'r') continue;
        if (off_idx > 0 && line[off_idx] != '\0') {
            char *s = line + off_idx;
            while (*s == ' ' || *s == '\t') s++;
            size_t len = strcspn(s, "\r\n");
            if (len >= sizeof(name)) len = sizeof(name) - 1;
            memcpy(name, s, len);
            name[len] = '\0';
        }
        if (should_skip_map_name(name)) continue;

        if (p->region_count == p->region_cap) {
            size_t new_cap = p->region_cap ? p->region_cap * 2 : 128;
            MemRegion *nr = (MemRegion *)realloc(p->regions, new_cap * sizeof(MemRegion));
            if (!nr) {
                fclose(fp);
                return -1;
            }
            p->regions = nr;
            p->region_cap = new_cap;
        }
        MemRegion *r = &p->regions[p->region_count++];
        r->start = start;
        r->end = end;
        snprintf(r->perms, sizeof(r->perms), "%s", perms);
        snprintf(r->name, sizeof(r->name), "%s", name);
        r->is_dalvik_heap = is_dalvik_heap_name(name);
        r->is_boot_image = is_boot_image_name(name);

        if (p->boot_image_base == 0 && r->is_boot_image) {
            p->boot_image_base = start;
        }
    }
    fclose(fp);
    return p->region_count > 0 ? 0 : -1;
}

static int proc_open(TargetProc *p, pid_t pid, uint64_t budget_ms, char *err_code, size_t err_code_sz, char *err_msg, size_t err_msg_sz) {
    memset(p, 0, sizeof(*p));
    p->pid = pid;
    p->mem_fd = -1;
    p->pagemap_fd = -1;
    p->pagemap_unavailable = false;
    p->deadline_ms = budget_ms > 0 ? (now_monotonic_ms() + budget_ms) : 0;

    if (proc_check_arm64(pid, err_code, err_code_sz, err_msg, err_msg_sz) != 0) {
        return -1;
    }
    if (proc_load_maps(p) != 0) {
        snprintf(err_code, err_code_sz, "MAPS_UNAVAILABLE");
        snprintf(err_msg, err_msg_sz, "Failed to read /proc/%d/maps", (int)pid);
        return -1;
    }
    return 0;
}

static void proc_close(TargetProc *p) {
    if (p->mem_fd >= 0) {
        close(p->mem_fd);
        p->mem_fd = -1;
    }
    if (p->pagemap_fd >= 0) {
        close(p->pagemap_fd);
        p->pagemap_fd = -1;
    }
    free(p->regions);
    p->regions = NULL;
    p->region_count = 0;
    p->region_cap = 0;
}

__attribute__((unused)) static bool proc_page_is_present(TargetProc *p, uint64_t page_addr) {
    page_addr = untag_addr(page_addr);
    if (p->pagemap_unavailable) return true;
    if (p->pagemap_fd < 0) {
        char path[64];
        snprintf(path, sizeof(path), "/proc/%d/pagemap", (int)p->pid);
        p->pagemap_fd = open(path, O_RDONLY);
        if (p->pagemap_fd < 0) {
            p->pagemap_unavailable = true;
            return true;
        }
    }
    uint64_t entry = 0;
    off_t offset = (off_t)((page_addr >> PAGE_SHIFT) * sizeof(uint64_t));
    if (pread(p->pagemap_fd, &entry, sizeof(entry), offset) != (ssize_t)sizeof(entry)) {
        return true;
    }
    /* bit 63: PAGE_PRESENT, bit 62: PAGE_SWAPPED */
    return (entry & ((1ULL << 63) | (1ULL << 62))) != 0;
}

static size_t proc_read_pagemap_batch(TargetProc *p, uint64_t start_page, size_t max_pages, uint64_t *entries) {
    start_page = untag_addr(start_page);
    if (p->pagemap_unavailable || max_pages == 0) return 0;
    if (p->pagemap_fd < 0) {
        char path[64];
        snprintf(path, sizeof(path), "/proc/%d/pagemap", (int)p->pid);
        p->pagemap_fd = open(path, O_RDONLY);
        if (p->pagemap_fd < 0) {
            p->pagemap_unavailable = true;
            return 0;
        }
    }
    off_t offset = (off_t)((start_page >> PAGE_SHIFT) * sizeof(uint64_t));
    ssize_t n = pread(p->pagemap_fd, entries, max_pages * sizeof(uint64_t), offset);
    if (n <= 0) {
        p->pagemap_unavailable = true;
        return 0;
    }
    return (size_t)n / sizeof(uint64_t);
}

static ssize_t proc_raw_read(TargetProc *p, uint64_t addr, void *buf, size_t len) {
    addr = untag_addr(addr);
    if (len == 0) return 0;
    if (!proc_is_readable(p, addr, len)) return -1;

    if (!p->vm_readv_disabled) {
        struct iovec local_iov = { .iov_base = buf, .iov_len = len };
        struct iovec remote_iov = { .iov_base = (void *)(uintptr_t)addr, .iov_len = len };
        ssize_t n = syscall(__NR_process_vm_readv, p->pid, &local_iov, 1UL, &remote_iov, 1UL, 0UL);
        if (n > 0) {
            p->bytes_read += (uint64_t)n;
            return n;
        }
        if (errno == ENOSYS || errno == EPERM || errno == EACCES) {
            p->vm_readv_disabled = true;
        } else {
            return -1;
        }
    }

    if (p->mem_fd < 0) {
        char path[64];
        snprintf(path, sizeof(path), "/proc/%d/mem", (int)p->pid);
        p->mem_fd = open(path, O_RDONLY);
        if (p->mem_fd < 0) return -1;
    }
    ssize_t n = pread(p->mem_fd, buf, len, (off_t)addr);
    if (n > 0) {
        p->bytes_read += (uint64_t)n;
        return n;
    }
    return -1;
}

static bool proc_read_cached_page(TargetProc *p, uint64_t page_addr, const uint8_t **out_page) {
    page_addr = untag_addr(page_addr);
    uint64_t slot_idx = (page_addr >> PAGE_SHIFT) & (PAGE_CACHE_SLOTS - 1U);
    PageCacheSlot *slot = &p->cache[slot_idx];
    if (slot->valid && slot->tag_page == page_addr) {
        *out_page = slot->data;
        return true;
    }
    if (!proc_is_readable(p, page_addr, PAGE_SIZE_BYTES)) {
        return false;
    }
    if (proc_raw_read(p, page_addr, slot->data, PAGE_SIZE_BYTES) != (ssize_t)PAGE_SIZE_BYTES) {
        return false;
    }
    slot->tag_page = page_addr;
    slot->valid = true;
    *out_page = slot->data;
    return true;
}

static bool proc_read(TargetProc *p, uint64_t addr, void *out, size_t len) {
    addr = untag_addr(addr);
    if (len == 0) return true;
    if (!proc_is_readable(p, addr, len)) return false;

    if (len >= PAGE_SIZE_BYTES) {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (proc_raw_read(p, addr, out, len) == (ssize_t)len) return true;
        }
        return false;
    }

    uint8_t *dst = (uint8_t *)out;
    size_t remaining = len;
    uint64_t cur = addr;
    while (remaining > 0) {
        uint64_t page_addr = cur & INSPECT_PAGE_MASK;
        size_t page_off = (size_t)(cur - page_addr);
        size_t chunk = PAGE_SIZE_BYTES - page_off;
        if (chunk > remaining) chunk = remaining;

        const uint8_t *page = NULL;
        if (proc_read_cached_page(p, page_addr, &page)) {
            memcpy(dst, page + page_off, chunk);
        } else {
            if (proc_raw_read(p, cur, dst, chunk) != (ssize_t)chunk) {
                return false;
            }
        }
        dst += chunk;
        cur += chunk;
        remaining -= chunk;
    }
    return true;
}

static inline bool proc_read_u32(TargetProc *p, uint64_t addr, uint32_t *out) {
    return proc_read(p, addr, out, sizeof(uint32_t));
}

static inline bool proc_read_i32(TargetProc *p, uint64_t addr, int32_t *out) {
    return proc_read(p, addr, out, sizeof(int32_t));
}

static inline bool proc_read_u64(TargetProc *p, uint64_t addr, uint64_t *out) {
    return proc_read(p, addr, out, sizeof(uint64_t));
}

static inline bool proc_read_i64(TargetProc *p, uint64_t addr, int64_t *out) {
    return proc_read(p, addr, out, sizeof(int64_t));
}

#endif
