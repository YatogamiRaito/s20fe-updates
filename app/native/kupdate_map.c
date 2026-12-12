/*
 * Block map of a file on the unencrypted /cache partition, in the AOSP format the recovery reads
 * for --update_package=@<map>:
 *     <block device>\n<file size> <block size>\n<range count>\n<start> <end>\n...   (end exclusive)
 * uncrypt only maps files under /data, which on this phone means rewriting encrypted user data
 * blocks; mapping the copy on /cache with FIEMAP reads the file system and writes nothing but
 * the map. No libc: raw arm64 system calls, no JNIEnv use (all arguments are plain integers).
 */
typedef unsigned long u64;
typedef unsigned int u32;
typedef long i64;

#define SYS_ioctl 29
#define SYS_write 64
#define SYS_fsync 82
#define FS_IOC_FIEMAP 0xC020660BUL
#define FIEMAP_FLAG_SYNC 1u
#define FIEMAP_EXTENT_LAST 0x1u
/* UNKNOWN DELALLOC ENCODED DATA_ENCRYPTED NOT_ALIGNED DATA_INLINE DATA_TAIL UNWRITTEN */
#define FIEMAP_EXTENT_BAD (0x2u | 0x4u | 0x8u | 0x80u | 0x100u | 0x200u | 0x400u | 0x800u)
#define BLK 4096UL
#define MAXEXT 256
#define MAXRANGES 256

struct fiemap_extent { u64 fe_logical, fe_physical, fe_length, fe_reserved64[2]; u32 fe_flags, fe_reserved[3]; };
struct fiemap { u64 fm_start, fm_length; u32 fm_flags, fm_mapped_extents, fm_extent_count, fm_reserved;
                struct fiemap_extent fm_extents[MAXEXT]; };

static i64 sc3(i64 n, i64 a, i64 b, i64 c) {
    register i64 x8 __asm__("x8") = n;
    register i64 x0 __asm__("x0") = a;
    register i64 x1 __asm__("x1") = b;
    register i64 x2 __asm__("x2") = c;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
}

void *memset(void *d, int c, unsigned long n) { unsigned char *p = d; while (n--) *p++ = (unsigned char)c; return d; }
void *memcpy(void *d, const void *s, unsigned long n) { unsigned char *p = d; const unsigned char *q = s; while (n--) *p++ = *q++; return d; }

static struct fiemap fm;
static u64 rs[MAXRANGES], re[MAXRANGES];
static char out[8192];

static int put_s(int at, const char *s) { while (*s && at < (int)sizeof(out) - 1) out[at++] = *s++; return at; }
static int put_u(int at, u64 v) {
    char t[24]; int n = 0;
    do { t[n++] = (char)('0' + v % 10); v /= 10; } while (v);
    while (n && at < (int)sizeof(out) - 1) out[at++] = t[--n];
    return at;
}

/* returns the number of ranges written, or a negative error code */
__attribute__((visibility("default")))
int Java_io_github_yatogamiraito_s20feupdates_MainActivity_makeBlockMap(void *env, void *cls, int zipfd, i64 size, int mapfd) {
    (void)env; (void)cls;
    if (size <= 0) return -1;
    if (sc3(SYS_fsync, zipfd, 0, 0) != 0) return -2;
    memset(&fm, 0, sizeof(fm));
    fm.fm_start = 0;
    fm.fm_length = (u64)size;
    fm.fm_flags = FIEMAP_FLAG_SYNC;
    fm.fm_extent_count = MAXEXT;
    if (sc3(SYS_ioctl, zipfd, (i64)FS_IOC_FIEMAP, (i64)&fm) != 0) return -3;
    u32 n = fm.fm_mapped_extents;
    if (n == 0 || n >= MAXEXT) return -4;
    if (!(fm.fm_extents[n - 1].fe_flags & FIEMAP_EXTENT_LAST)) return -5;

    u64 need = ((u64)size + BLK - 1) / BLK; /* blocks the file needs */
    u64 next = 0;                           /* next logical block expected */
    int nr = 0;
    for (u32 i = 0; i < n && next < need; i++) {
        struct fiemap_extent *e = &fm.fm_extents[i];
        if (e->fe_flags & FIEMAP_EXTENT_BAD) return -6;
        if ((e->fe_logical | e->fe_physical | e->fe_length) % BLK) return -7;
        if (e->fe_logical / BLK != next) return -8; /* a hole or out of order */
        u64 start = e->fe_physical / BLK, len = e->fe_length / BLK;
        if (next + len > need) len = need - next;
        if (nr && re[nr - 1] == start) {
            re[nr - 1] += len;
        } else {
            if (nr >= MAXRANGES) return -9;
            rs[nr] = start; re[nr] = start + len; nr++;
        }
        next += len;
    }
    if (next != need) return -10;

    int at = put_s(0, "/dev/block/bootdevice/by-name/cache\n");
    at = put_u(at, (u64)size); at = put_s(at, " "); at = put_u(at, BLK); at = put_s(at, "\n");
    at = put_u(at, (u64)nr); at = put_s(at, "\n");
    for (int i = 0; i < nr; i++) { at = put_u(at, rs[i]); at = put_s(at, " "); at = put_u(at, re[i]); at = put_s(at, "\n"); }
    if (at >= (int)sizeof(out) - 1) return -11;
    if (sc3(SYS_write, mapfd, (i64)out, at) != at) return -12;
    if (sc3(SYS_fsync, mapfd, 0, 0) != 0) return -13;
    return nr;
}
