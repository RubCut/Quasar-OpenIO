#define _GNU_SOURCE
#include "interpose.h"
#include "sha256.h"
#ifdef __ANDROID__
#include <android/dlext.h>
#endif
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <linux/memfd.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/syscall.h>
#include <unistd.h>

/* Generated from actual local ELF notes, never a hand-transcribed identity. */
#include "build_identity.h"
static bool span(size_t size,size_t off,size_t n){return off<=size && n<=size-off;}
static bool notes(const uint8_t *p,size_t n,const uint8_t expected[16]) {
    while(n>=12) {
        Elf32_Nhdr h;memcpy(&h,p,12);
        size_t names=((size_t)h.n_namesz+3)&~(size_t)3;
        size_t desc=((size_t)h.n_descsz+3)&~(size_t)3;
        if(!span(n,12,names) || !span(n,12+names,desc))return false;
        if(h.n_type==NT_GNU_BUILD_ID && h.n_namesz==4 && h.n_descsz==16 &&
           !memcmp(p+12,"GNU",4) && !memcmp(p+12+names,expected,16))return true;
        p+=12+names+desc;n-=12+names+desc;
    }
    return false;
}
static int verify_image(const uint8_t *p,size_t n) {
    if(n!=PRIMARY_STOCK_SIZE)return -EINVAL;
    struct qms_sha256 hash;uint8_t digest[32];
    qms_sha_init(&hash);qms_sha_update(&hash,p,n);qms_sha_final(&hash,digest);
    if(memcmp(digest,expected_primary_sha256,sizeof(digest)))return -EINVAL;
    Elf32_Ehdr e;memcpy(&e,p,sizeof(e));
    if(memcmp(e.e_ident,ELFMAG,SELFMAG) || e.e_ident[EI_CLASS]!=ELFCLASS32 ||
       e.e_ident[EI_DATA]!=ELFDATA2LSB || e.e_machine!=EM_ARM || e.e_type!=ET_DYN ||
       e.e_phentsize!=sizeof(Elf32_Phdr) || e.e_shentsize!=sizeof(Elf32_Shdr) ||
       !span(n,e.e_phoff,(size_t)e.e_phnum*sizeof(Elf32_Phdr)) ||
       !span(n,e.e_shoff,(size_t)e.e_shnum*sizeof(Elf32_Shdr)))return -EINVAL;
    bool id=false;unsigned slots=0;
    for(unsigned i=0;i<e.e_phnum;i++) {
        Elf32_Phdr h;memcpy(&h,p+e.e_phoff+i*sizeof(h),sizeof(h));
        if(h.p_type==PT_NOTE && span(n,h.p_offset,h.p_filesz) &&
           notes(p+h.p_offset,h.p_filesz,expected_primary_id))id=true;
    }
    if(!id)return -EINVAL;
    for(unsigned i=0;i<e.e_shnum;i++) {
        Elf32_Shdr r;memcpy(&r,p+e.e_shoff+i*sizeof(r),sizeof(r));
        if(r.sh_type!=SHT_REL)continue;
        if(r.sh_entsize!=sizeof(Elf32_Rel) || r.sh_link>=e.e_shnum ||
           r.sh_size%sizeof(Elf32_Rel) || !span(n,r.sh_offset,r.sh_size))return -EINVAL;
        Elf32_Shdr sy;memcpy(&sy,p+e.e_shoff+r.sh_link*sizeof(sy),sizeof(sy));
        if(sy.sh_type!=SHT_DYNSYM || sy.sh_entsize!=sizeof(Elf32_Sym) ||
           sy.sh_link>=e.e_shnum || !span(n,sy.sh_offset,sy.sh_size))return -EINVAL;
        Elf32_Shdr str;memcpy(&str,p+e.e_shoff+sy.sh_link*sizeof(str),sizeof(str));
        if(str.sh_type!=SHT_STRTAB || !span(n,str.sh_offset,str.sh_size))return -EINVAL;
        for(size_t j=0;j<r.sh_size/sizeof(Elf32_Rel);j++) {
            Elf32_Rel rel;memcpy(&rel,p+r.sh_offset+j*sizeof(rel),sizeof(rel));
            if(ELF32_R_SYM(rel.r_info)>=sy.sh_size/sizeof(Elf32_Sym))return -EINVAL;
            Elf32_Sym s;memcpy(&s,p+sy.sh_offset+ELF32_R_SYM(rel.r_info)*sizeof(s),sizeof(s));
            bool pcm=span(str.sh_size,s.st_name,9) &&
                     !memcmp(p+str.sh_offset+s.st_name,"pcm_read",9);
            if(!pcm && rel.r_offset!=0x48a54)continue;
            if(!pcm || rel.r_offset!=0x48a54 || s.st_shndx!=SHN_UNDEF ||
               ELF32_R_TYPE(rel.r_info)!=R_ARM_JUMP_SLOT)return -EINVAL;
            slots++;
        }
    }
    return slots==1?0:-EINVAL;
}
/* One immutable snapshot. Verify the source bytes, seal the copy, then verify
 * those sealed bytes again before the dynamic linker can run constructors. */
static int verified_memfd(const uint8_t *p,size_t n) {
    int rc=verify_image(p,n);if(rc)return rc;
    int fd=(int)syscall(__NR_memfd_create,"openio-primary-stock-921",MFD_CLOEXEC|MFD_ALLOW_SEALING);
    if(fd<0)return -errno;
    size_t at=0;
    while(at<n) {
        ssize_t count=write(fd,p+at,n-at);
        if(count<0 && errno==EINTR)continue;
        if(count<=0) {rc=count<0?-errno:-EIO;goto bad;}
        at+=(size_t)count;
    }
    int seals=F_SEAL_WRITE|F_SEAL_GROW|F_SEAL_SHRINK|F_SEAL_SEAL;
    if(fcntl(fd,F_ADD_SEALS,seals)) {rc=-errno;goto bad;}
    int observed=fcntl(fd,F_GET_SEALS);
    if(observed<0 || (observed&seals)!=seals) {rc=-EPERM;goto bad;}
    const uint8_t *copy=mmap(NULL,n,PROT_READ,MAP_PRIVATE,fd,0);
    if(copy==MAP_FAILED) {rc=-errno;goto bad;}
    rc=verify_image(copy,n);munmap((void *)copy,n);
    if(rc)goto bad;
    return fd;
bad:
    close(fd);return rc;
}
/* Only an aligned word on a currently read-only, private, non-executable page
 * may change. RTLD_NOW must already have resolved the primary's import table. */
static int swap_readonly_slot(uintptr_t *slot,uintptr_t target,uintptr_t replacement) {
    long page_size=sysconf(_SC_PAGESIZE);
    if(page_size!=4096 || (uintptr_t)slot%sizeof(*slot))return -ENOSYS;
    uintptr_t start=(uintptr_t)slot&~(uintptr_t)(page_size-1);
    FILE *maps=fopen("/proc/self/maps","re");
    if(!maps)return -errno;
    char line[1024];bool readonly=false;
    while(fgets(line,sizeof(line),maps)) {
        unsigned long a,b;char perms[5];
        if(sscanf(line,"%lx-%lx %4s",&a,&b,perms)==3 &&
           start>=a && start+(uintptr_t)page_size<=b && !strcmp(perms,"r--p")) {
            readonly=true;break;
        }
    }
    fclose(maps);
    if(!readonly || __atomic_load_n(slot,__ATOMIC_ACQUIRE)!=target)return -EINVAL;
    void *page=(void *)start;
    if(mprotect(page,(size_t)page_size,PROT_READ|PROT_WRITE))return -errno;
    uintptr_t expected=target;
    bool changed=__atomic_compare_exchange_n(slot,&expected,replacement,false,
                                             __ATOMIC_RELEASE,__ATOMIC_RELAXED);
    if(mprotect(page,(size_t)page_size,PROT_READ)) {
        if(changed)__atomic_store_n(slot,target,__ATOMIC_RELEASE);
        /* Do not keep running with a writable RELRO page if restore fails. */
        if(mprotect(page,(size_t)page_size,PROT_READ))abort();
        return -EACCES;
    }
    return changed?0:-EBUSY;
}
#if UINTPTR_MAX == UINT32_MAX
struct loaded { uintptr_t base;const uint8_t *id;bool found,slot; };
static int loaded_cb(struct dl_phdr_info *i,size_t size,void *ctx) {
    (void)size;struct loaded *l=ctx;
    if((uintptr_t)i->dlpi_addr!=l->base)return 0;
    for(unsigned j=0;j<i->dlpi_phnum;j++) {
        const ElfW(Phdr) *p=&i->dlpi_phdr[j];
        if(p->p_type==PT_NOTE && notes((const uint8_t *)(l->base+p->p_vaddr),p->p_memsz,l->id))
            l->found=true;
        if(p->p_type==PT_GNU_RELRO && p->p_vaddr<=0x48a54 &&
           p->p_memsz>=4 && 0x48a54-p->p_vaddr<=p->p_memsz-4)l->slot=true;
    }
    return 1;
}
static bool loaded_id(uintptr_t base,const uint8_t *id,bool require_slot) {
    struct loaded l={.base=base,.id=id};dl_iterate_phdr(loaded_cb,&l);
    return l.found && (!require_slot || l.slot);
}
#ifdef __ANDROID__
/* Match loaded stock to the immutable memfd actually passed to the linker. */
static bool mapped_file(uintptr_t address,const struct stat *st,uintptr_t base,off_t offset) {
    FILE *f=fopen("/proc/self/maps","re");if(!f)return false;
    char line[1024],perms[5];bool match=false;
    while(fgets(line,sizeof(line),f)) {
        unsigned long a,b,file_offset;unsigned long long inode;unsigned dev_major,dev_minor;
        if(sscanf(line,"%lx-%lx %4s %lx %x:%x %llu",&a,&b,perms,&file_offset,
                  &dev_major,&dev_minor,&inode)==7 && address>=a && address<b &&
           inode==(unsigned long long)st->st_ino && dev_major==major(st->st_dev) &&
           dev_minor==minor(st->st_dev) && (!base || (a==base && file_offset==(unsigned long)offset))) {
            match=true;break;
        }
    }
    fclose(f);return match;
}
struct stock_loaded {const struct stat *st;uintptr_t base;unsigned count;};
static int stock_loaded_cb(struct dl_phdr_info *i,size_t size,void *ctx) {
    (void)size;struct stock_loaded *b=ctx;
    for(unsigned j=0;j<i->dlpi_phnum;j++) {
        const ElfW(Phdr) *p=&i->dlpi_phdr[j];
        if(p->p_type==PT_NOTE && notes((const uint8_t *)(i->dlpi_addr+p->p_vaddr),
                                     p->p_memsz,expected_primary_id) &&
           mapped_file(i->dlpi_addr,b->st,i->dlpi_addr,0)) {
            b->base=i->dlpi_addr;b->count++;break;
        }
    }
    return 0;
}
#endif
#endif
int load_stock_hal(void **out) {
    if(!out)return -EINVAL;
    *out=NULL;
#if !defined(__ANDROID__) || UINTPTR_MAX != UINT32_MAX
    return -ENOSYS;
#else
    if(sysconf(_SC_PAGESIZE)!=4096)return -ENOSYS;
    int file=open(PRIMARY_STOCK_PATH,O_RDONLY|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK);
    if(file<0)return -errno;
    struct stat st;
    int rc=-EINVAL;
    if(fstat(file,&st) || !S_ISREG(st.st_mode) || st.st_uid!=0 || (st.st_mode&022) ||
       st.st_size!=PRIMARY_STOCK_SIZE) {close(file);return rc;}
    uint8_t *image=malloc(PRIMARY_STOCK_SIZE);
    if(!image) {close(file);return -ENOMEM;}
    size_t at=0;
    while(at<PRIMARY_STOCK_SIZE) {
        ssize_t n=pread(file,image+at,PRIMARY_STOCK_SIZE-at,(off_t)at);
        if(n<0 && errno==EINTR)continue;
        if(n<=0) {rc=n<0?-errno:-EIO;close(file);free(image);return rc;}
        at+=(size_t)n;
    }
    close(file);
    int fd=verified_memfd(image,PRIMARY_STOCK_SIZE);free(image);
    if(fd<0)return fd;
    if(fstat(fd,&st)) {rc=-errno;goto end;}
    const android_dlextinfo ext={.flags=ANDROID_DLEXT_USE_LIBRARY_FD,.library_fd=fd};
    void *handle=android_dlopen_ext(PRIMARY_STOCK_NAME,RTLD_NOW|RTLD_LOCAL,&ext);
    if(!handle) {rc=-ENOENT;goto end;}
    /* No HMI lookup/dereference until mapped BuildID and memfd inode agree. */
    struct stock_loaded loaded={.st=&st};dl_iterate_phdr(stock_loaded_cb,&loaded);
    if(loaded.count!=1 || !loaded_id(loaded.base,expected_primary_id,true)) {
        dlclose(handle);rc=-EINVAL;goto end;
    }
    void *hmi=dlsym(handle,"HMI");Dl_info info;
    if(!hmi || !dladdr(hmi,&info) || (uintptr_t)info.dli_fbase!=loaded.base) {
        dlclose(handle);rc=-EINVAL;goto end;
    }
    *out=handle;rc=0;
end:
    close(fd);return rc;
#endif
}
int install_pcm_hook(void *original,pcm_reader replacement,pcm_reader *real) {
#if UINTPTR_MAX != UINT32_MAX
    (void)original;(void)replacement;(void)real;return -ENOSYS;
#else
    const void *hmi=dlsym(original,"HMI");Dl_info mod, pcm;
    if(!hmi || !dladdr(hmi,&mod) || !loaded_id((uintptr_t)mod.dli_fbase,expected_primary_id,true))
        return -EINVAL;
    void *tiny=dlopen("libtinyalsav2.so",RTLD_NOW|RTLD_LOCAL);
    if(!tiny)return -ENOENT;
    pcm_reader actual=(pcm_reader)dlsym(tiny,"pcm_read");
    if(!actual || !dladdr((void *)actual,&pcm) ||
       !loaded_id((uintptr_t)pcm.dli_fbase,expected_tiny_id,false)) {dlclose(tiny);return -EINVAL;}
    const char *name=strrchr(pcm.dli_fname,'/');name=name?name+1:pcm.dli_fname;
    if(strcmp(name,"libtinyalsav2.so")) {dlclose(tiny);return -EINVAL;}
    uintptr_t *slot=(uintptr_t *)((uintptr_t)mod.dli_fbase+0x48a54);
    if(__atomic_load_n(slot,__ATOMIC_ACQUIRE)!=(uintptr_t)actual) {dlclose(tiny);return -EINVAL;}
    *real=actual; /* Initialized before publishing hook to another thread. */
    int rc=swap_readonly_slot(slot,(uintptr_t)actual,(uintptr_t)replacement);
    if(rc)dlclose(tiny); /* Successful hook retains its defining DSO reference. */
    return rc;
#endif
}
#ifdef HOST_TEST
int delivery_test_image(const void *p,size_t n) {return verify_image(p,n);}
int delivery_test_memfd(const void *p,size_t n) {return verified_memfd(p,n);}
int delivery_test_swap(uintptr_t *p,uintptr_t old,uintptr_t value) {
    return swap_readonly_slot(p,old,value);
}
#endif
