#define _GNU_SOURCE
#include "identity.h"
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <linux/memfd.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

static uint32_t ror(uint32_t x, unsigned n) { return (x>>n)|(x<<(32-n)); }
static void compress(uint32_t h[8], const uint8_t *p) {
    static const uint32_t k[64] = {
        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
        0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
        0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
        0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
        0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
    };
    uint32_t w[64];
    for (unsigned i=0;i<16;i++)
        w[i]=(uint32_t)p[4*i]<<24|(uint32_t)p[4*i+1]<<16|(uint32_t)p[4*i+2]<<8|p[4*i+3];
    for (unsigned i=16;i<64;i++) {
        uint32_t x=w[i-15], y=w[i-2];
        w[i]=w[i-16]+(ror(x,7)^ror(x,18)^(x>>3))+w[i-7]+(ror(y,17)^ror(y,19)^(y>>10));
    }
    uint32_t a=h[0],b=h[1],c=h[2],d=h[3],e=h[4],f=h[5],g=h[6],v=h[7];
    for (unsigned i=0;i<64;i++) {
        uint32_t t1=v+(ror(e,6)^ror(e,11)^ror(e,25))+((e&f)^(~e&g))+k[i]+w[i];
        uint32_t t2=(ror(a,2)^ror(a,13)^ror(a,22))+((a&b)^(a&c)^(b&c));
        v=g;g=f;f=e;e=d+t1;d=c;c=b;b=a;a=t1+t2;
    }
    h[0]+=a;h[1]+=b;h[2]+=c;h[3]+=d;h[4]+=e;h[5]+=f;h[6]+=g;h[7]+=v;
}
void identity_sha256(const uint8_t *data, size_t size, char out[65]) {
    uint32_t h[8]={0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19};
    size_t blocks=size/64, tail=size%64;
    for (size_t i=0;i<blocks;i++) compress(h,data+64*i);
    uint8_t last[128]={0};
    if (tail) memcpy(last,data+blocks*64,tail);
    last[tail]=0x80;
    size_t padded=tail<56?64:128;
    uint64_t bits=(uint64_t)size*8;
    for (unsigned i=0;i<8;i++) last[padded-1-i]=(uint8_t)(bits>>(8*i));
    compress(h,last);
    if (padded==128) compress(h,last+64);
    static const char hex[]="0123456789abcdef";
    for (unsigned i=0;i<32;i++) {
        unsigned v=(h[i/4]>>(24-8*(i%4)))&255;
        out[2*i]=hex[v>>4];out[2*i+1]=hex[v&15];
    }
    out[64]=0;
}
static int notes_match(const uint8_t *p, size_t size, const char *wanted) {
    while (size>=12) {
        uint32_t n,d,t;
        memcpy(&n,p,4);memcpy(&d,p+4,4);memcpy(&t,p+8,4);
        size_t na=((size_t)n+3)&~(size_t)3, da=((size_t)d+3)&~(size_t)3;
        if (na<n || da<d || na>size-12 || da>size-12-na) return 0;
        if (n==4 && t==NT_GNU_BUILD_ID && !memcmp(p+12,"GNU\0",4) && strlen(wanted)==2*(size_t)d) {
            static const char hex[]="0123456789abcdef";
            const uint8_t *value=p+12+na;
            for (uint32_t i=0;i<d;i++)
                if (wanted[2*i]!=hex[value[i]>>4] || wanted[2*i+1]!=hex[value[i]&15]) return 0;
            return 1;
        }
        p+=12+na+da;size-=12+na+da;
    }
    return 0;
}
static int file_elf(const uint8_t *data, size_t size, const struct identity *e) {
    if (size<EI_NIDENT || memcmp(data,ELFMAG,SELFMAG) || data[EI_CLASS]!=e->elf_class ||
        data[EI_DATA]!=ELFDATA2LSB || data[EI_VERSION]!=EV_CURRENT) return 0;
    uint64_t off;
    uint16_t width,count,machine,type;
    if (e->elf_class==ELFCLASS32) {
        if (size<sizeof(Elf32_Ehdr)) return 0;
        Elf32_Ehdr h;memcpy(&h,data,sizeof(h));
        off=h.e_phoff;width=h.e_phentsize;count=h.e_phnum;machine=h.e_machine;type=h.e_type;
        if (width!=sizeof(Elf32_Phdr)) return 0;
    } else if (e->elf_class==ELFCLASS64) {
        if (size<sizeof(Elf64_Ehdr)) return 0;
        Elf64_Ehdr h;memcpy(&h,data,sizeof(h));
        off=h.e_phoff;width=h.e_phentsize;count=h.e_phnum;machine=h.e_machine;type=h.e_type;
        if (width!=sizeof(Elf64_Phdr)) return 0;
    } else return 0;
    if (machine!=e->machine || type!=ET_DYN || off>size || count>(size-off)/width) return 0;
    for (unsigned i=0;i<count;i++) {
        uint64_t start,len;
        uint32_t kind;
        if (e->elf_class==ELFCLASS32) {
            Elf32_Phdr h;memcpy(&h,data+off+i*width,sizeof(h));
            start=h.p_offset;len=h.p_filesz;kind=h.p_type;
        } else {
            Elf64_Phdr h;memcpy(&h,data+off+i*width,sizeof(h));
            start=h.p_offset;len=h.p_filesz;kind=h.p_type;
        }
        if (kind==PT_NOTE && start<=size && len<=size-start && notes_match(data+start,len,e->build_id)) return 1;
    }
    return 0;
}
static uint8_t *read_verified(int fd, const struct identity *e, int *status) {
    struct stat before,after;
    *status=-ELIBBAD;
    uint8_t *data=NULL;
    if (!e->size || e->size>32*1024*1024 || fstat(fd,&before) ||
        !S_ISREG(before.st_mode) || before.st_size!=(off_t)e->size) goto fail;
    data=malloc(e->size);
    if (!data) {*status=-ENOMEM;goto fail;}
    size_t at=0;
    while (at<e->size) {
        ssize_t n=pread(fd,data+at,e->size-at,(off_t)at);
        if (n<0 && errno==EINTR) continue;
        if (n<=0) goto fail;
        at+=(size_t)n;
    }
    char hash[65];identity_sha256(data,e->size,hash);
    if (strcmp(hash,e->sha256) || !file_elf(data,e->size,e)) goto fail;
    if (fstat(fd,&after) || before.st_size!=after.st_size ||
        before.st_mtim.tv_sec!=after.st_mtim.tv_sec || before.st_mtim.tv_nsec!=after.st_mtim.tv_nsec ||
        before.st_ctim.tv_sec!=after.st_ctim.tv_sec || before.st_ctim.tv_nsec!=after.st_ctim.tv_nsec) goto fail;
    *status=0;return data;
fail:
    free(data);return NULL;
}
int identity_open(const char *path, const struct identity *e) {
    if (!path || path[0]!='/') return -EINVAL;
    int fd=open(path,O_RDONLY|O_CLOEXEC|O_NOFOLLOW);
    if (fd<0) return -errno;
    int rc;uint8_t *data=read_verified(fd,e,&rc);
    free(data);
    if (rc) {close(fd);return rc;}
    return fd;
}
int identity_sealed_copy(const char *path, const struct identity *e, const char *name) {
    if (!path || path[0]!='/') return -EINVAL;
    int source=open(path,O_RDONLY|O_CLOEXEC|O_NOFOLLOW);
    if (source<0) return -errno;
    int rc;uint8_t *data=read_verified(source,e,&rc);
    close(source);
    if (!data) return rc;
    /* No path-based dlopen of /data: only this exact verified snapshot is loaded. */
    int fd=(int)syscall(__NR_memfd_create,name,MFD_CLOEXEC|MFD_ALLOW_SEALING);
    if (fd<0) {rc=-errno;free(data);return rc;}
    size_t at=0;
    while (at<e->size) {
        ssize_t n=write(fd,data+at,e->size-at);
        if (n<0 && errno==EINTR) continue;
        if (n<=0) {rc=n<0?-errno:-EIO;goto fail;}
        at+=(size_t)n;
    }
    int seals=F_SEAL_WRITE|F_SEAL_GROW|F_SEAL_SHRINK|F_SEAL_SEAL;
    if (fcntl(fd,F_ADD_SEALS,seals)<0 || fcntl(fd,F_GET_SEALS)!=seals || lseek(fd,0,SEEK_SET)<0) {
        rc=-EPERM;goto fail;
    }
    free(data);return fd;
fail:
    free(data);close(fd);return rc;
}
struct loaded_check { uintptr_t base; const struct identity *expected; int match; };
static int loaded_callback(struct dl_phdr_info *info, size_t size, void *opaque) {
    (void)size;
    struct loaded_check *c=opaque;
    if ((uintptr_t)info->dlpi_addr!=c->base) return 0;
    for (unsigned i=0;i<info->dlpi_phnum;i++) {
        const ElfW(Phdr) *p=&info->dlpi_phdr[i];
        if (p->p_type!=PT_NOTE) continue;
        /* Only inspect notes covered by readable loaded segments. */
        for (unsigned j=0;j<info->dlpi_phnum;j++) {
            const ElfW(Phdr) *load=&info->dlpi_phdr[j];
            if (load->p_type!=PT_LOAD || !(load->p_flags&PF_R) || p->p_vaddr<load->p_vaddr) continue;
            uintptr_t delta=p->p_vaddr-load->p_vaddr;
            if (delta<=load->p_memsz && p->p_memsz<=load->p_memsz-delta &&
                notes_match((const uint8_t *)(c->base+p->p_vaddr),p->p_memsz,c->expected->build_id)) {
                c->match=1;return 1;
            }
        }
    }
    return 1;
}
int identity_loaded(const void *symbol, const char *path, const struct identity *e) {
    Dl_info d;
    if (!symbol || !dladdr(symbol,&d) || !d.dli_fname || (path && strcmp(d.dli_fname,path))) return 0;
    struct loaded_check c={(uintptr_t)d.dli_fbase,e,0};
    dl_iterate_phdr(loaded_callback,&c);
    return c.match;
}
int identity_same_image(const void *a, const void *b) {
    Dl_info x,y;
    return a && b && dladdr(a,&x) && dladdr(b,&y) && x.dli_fbase==y.dli_fbase;
}
