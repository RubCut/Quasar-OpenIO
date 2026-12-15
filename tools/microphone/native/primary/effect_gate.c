#define _GNU_SOURCE
#include "effect_gate.h"
#include "sha256.h"
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>

struct identity { size_t size;uint8_t hash[32],id[20]; };
static uint16_t le16(const uint8_t *p) {return (uint16_t)(p[0]|(uint16_t)p[1]<<8);}
static uint32_t le32(const uint8_t *p) {
    uint32_t x=0;for(unsigned j=0;j<4;j++)x|=(uint32_t)p[j]<<(j*8);return x;
}
static uint64_t le64(const uint8_t *p) {
    uint64_t x=0;for(unsigned j=0;j<8;j++)x|=(uint64_t)p[j]<<(j*8);return x;
}
static bool span(size_t n,size_t at,size_t count) {return at<=n && count<=n-at;}
static bool unchanged(const struct stat *a,const struct stat *b) {
    return a->st_dev==b->st_dev && a->st_ino==b->st_ino && a->st_size==b->st_size &&
        a->st_mtim.tv_sec==b->st_mtim.tv_sec && a->st_mtim.tv_nsec==b->st_mtim.tv_nsec &&
        a->st_ctim.tv_sec==b->st_ctim.tv_sec && a->st_ctim.tv_nsec==b->st_ctim.tv_nsec;
}
static bool protected_file(const struct stat *s,uid_t owner) {
    return S_ISREG(s->st_mode) && s->st_uid==owner && !(s->st_mode&022) && s->st_nlink==1;
}
static bool read_all(int fd,uint8_t *p,size_t n) {
    size_t at=0;
    while(at<n) {
        ssize_t got=pread(fd,p+at,n-at,(off_t)at);
        if(got<0 && errno==EINTR)continue;
        if(got<=0)return false;
        at+=(size_t)got;
    }
    return true;
}
static unsigned machine(void) {
#ifdef HOST_TEST
#if defined(__x86_64__)
    return EM_X86_64;
#elif defined(__aarch64__)
    return EM_AARCH64;
#else
#error Unsupported host admission-test architecture
#endif
#else
    return EM_ARM;
#endif
}
static bool read_identity(const struct effect_gate *g,struct identity *id) {
    int dir=open(g->directory,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK);
    if(dir<0)return false;
    struct stat s,after;
    bool ok=!fstat(dir,&s) && s.st_uid==g->owner && !(s.st_mode&022);
    int fd=ok?openat(dir,EFFECT_IDENTITY_FILE,O_RDONLY|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK):-1;
    close(dir);if(fd<0)return false;
    uint8_t p[EFFECT_IDENTITY_SIZE];
    ok=!fstat(fd,&s) && protected_file(&s,g->owner) && s.st_size==sizeof(p) &&
        read_all(fd,p,sizeof(p)) && !fstat(fd,&after) && unchanged(&s,&after);
    close(fd);
    if(!ok || memcmp(p,"OIOEF1\0\0",8) || le32(p+8)!=1 ||
       le16(p+12)!=(sizeof(void *)==4?ELFCLASS32:ELFCLASS64) ||
       le16(p+14)!=machine() || le32(p+76) || le64(p+16)<sizeof(ElfW(Ehdr)) ||
       le64(p+16)>32*1024*1024)return false;
    id->size=(size_t)le64(p+16);memcpy(id->hash,p+24,32);memcpy(id->id,p+56,20);
    return true;
}
static bool notes(const uint8_t *p,size_t n,const uint8_t id[20]) {
    while(n>=12) {
        uint32_t name=le32(p),desc=le32(p+4),type=le32(p+8);
        size_t a=((size_t)name+3)&~(size_t)3,b=((size_t)desc+3)&~(size_t)3;
        if(a<name || b<desc || !span(n,12,a) || !span(n,12+a,b))return false;
        if(type==NT_GNU_BUILD_ID && name==4 && desc==20 &&
           !memcmp(p+12,"GNU\0",4) && !memcmp(p+12+a,id,20))return true;
        p+=12+a+b;n-=12+a+b;
    }
    return false;
}
static bool file_image(int fd,const struct identity *id,const struct stat *before) {
    uint8_t *p=malloc(id->size);if(!p)return false;
    struct stat after;bool ok=read_all(fd,p,id->size) && !fstat(fd,&after) && unchanged(before,&after);
    struct qms_sha256 h;uint8_t hash[32];
    if(ok) {
        qms_sha_init(&h);qms_sha_update(&h,p,id->size);qms_sha_final(&h,hash);
        ok=!memcmp(hash,id->hash,32);
    }
    ElfW(Ehdr) e;
    if(ok) {
        memcpy(&e,p,sizeof(e));
        ok=!memcmp(e.e_ident,ELFMAG,SELFMAG) && e.e_ident[EI_CLASS]==(sizeof(void *)==4?ELFCLASS32:ELFCLASS64) &&
            e.e_ident[EI_DATA]==ELFDATA2LSB && e.e_ident[EI_VERSION]==EV_CURRENT &&
            e.e_type==ET_DYN && e.e_machine==machine() && e.e_phnum && e.e_phnum<=512 &&
            e.e_phentsize==sizeof(ElfW(Phdr)) && span(id->size,e.e_phoff,(size_t)e.e_phnum*sizeof(ElfW(Phdr)));
    }
    bool found=false;
    if(ok)for(unsigned j=0;j<e.e_phnum;j++) {
        ElfW(Phdr) ph;memcpy(&ph,p+e.e_phoff+j*sizeof(ph),sizeof(ph));
        if(ph.p_type==PT_LOAD && ((ph.p_flags&(PF_X|PF_W))==(PF_X|PF_W) ||
           !span(id->size,ph.p_offset,ph.p_filesz) || ph.p_filesz>ph.p_memsz))ok=false;
        if(ph.p_type==PT_NOTE && span(id->size,ph.p_offset,ph.p_filesz) &&
           notes(p+ph.p_offset,ph.p_filesz,id->id))found=true;
    }
    free(p);return ok && found;
}
static uintptr_t code_address(const void *p) {
#if defined(__arm__)
    return (uintptr_t)p&~(uintptr_t)1;
#else
    return (uintptr_t)p;
#endif
}
static bool defining(const void *p,const char *path,uintptr_t base) {
    Dl_info d;
    return p && dladdr(p,&d) && d.dli_fname && !strcmp(d.dli_fname,path) &&
        (uintptr_t)d.dli_fbase==base;
}
static bool mapped(uintptr_t address,size_t bytes,const struct stat *st,uint64_t offset,bool executable) {
    FILE *f=fopen("/proc/self/maps","re");if(!f)return false;
    char line[2048],perms[5];bool ok=false;
    while(fgets(line,sizeof(line),f)) {
        unsigned long a,b,off;unsigned major_n,minor_n;unsigned long long inode;
        if(sscanf(line,"%lx-%lx %4s %lx %x:%x %llu",&a,&b,perms,&off,&major_n,&minor_n,&inode)!=7)continue;
        if(address>=a && address<b && bytes<=b-address && perms[0]=='r' &&
           (!executable || (perms[2]=='x' && perms[1]!='w')) &&
           inode==(unsigned long long)st->st_ino && major_n==major(st->st_dev) && minor_n==minor(st->st_dev) &&
           (uint64_t)off+(address-a)==offset) {ok=true;break;}
    }
    fclose(f);return ok;
}
static bool covered(const struct dl_phdr_info *i,uintptr_t address,size_t bytes,unsigned flags,
                    const struct stat *st) {
    if(address<(uintptr_t)i->dlpi_addr)return false;
    uintptr_t at=address-(uintptr_t)i->dlpi_addr;
    for(unsigned j=0;j<i->dlpi_phnum;j++) {
        const ElfW(Phdr) *p=&i->dlpi_phdr[j];
        if(p->p_type==PT_LOAD && (p->p_flags&flags)==flags && at>=p->p_vaddr &&
           at-p->p_vaddr<=p->p_filesz && bytes<=p->p_filesz-(at-p->p_vaddr) &&
           mapped(address,bytes,st,(uint64_t)p->p_offset+(at-p->p_vaddr),(flags&PF_X)!=0))return true;
    }
    return false;
}
struct loaded_check {
    const struct effect_gate *gate;const struct identity *id;const struct stat *st;
    uintptr_t base;void *aeli,*cap;unsigned canonical_count,file_count;bool valid;
};
static int loaded(struct dl_phdr_info *i,size_t size,void *opaque) {
    (void)size;struct loaded_check *c=opaque;
    if(i->dlpi_name && !strcmp(i->dlpi_name,c->gate->path))c->canonical_count++;
    if(mapped((uintptr_t)i->dlpi_addr,1,c->st,0,false))c->file_count++;
    if((uintptr_t)i->dlpi_addr!=c->base || !i->dlpi_phnum || i->dlpi_phnum>512)return 0;
    if(!covered(i,(uintptr_t)c->aeli,sizeof(struct delivery_effect_library),PF_R,c->st) ||
       !covered(i,code_address(c->cap),1,PF_R|PF_X,c->st))return 0;
    bool id=false;
    for(unsigned j=0;j<i->dlpi_phnum;j++) {
        const ElfW(Phdr) *p=&i->dlpi_phdr[j];
        if(p->p_type==PT_NOTE && p->p_filesz<=1024*1024 &&
           p->p_vaddr<=UINTPTR_MAX-c->base &&
           covered(i,c->base+p->p_vaddr,p->p_filesz,PF_R,c->st) &&
           notes((const uint8_t *)(c->base+p->p_vaddr),p->p_filesz,c->id->id))id=true;
    }
    if(!id)return 0;
    struct delivery_effect_library a;memcpy(&a,c->aeli,sizeof(a));
    if(a.tag!=EFFECT_LIBRARY_TAG || a.version!=EFFECT_LIBRARY_API)return 0;
    const void *callbacks[]={(const void *)a.create,(const void *)a.release,(const void *)a.descriptor};
    for(unsigned j=0;j<3;j++)if(!defining(callbacks[j],c->gate->path,c->base) ||
        !covered(i,code_address(callbacks[j]),1,PF_R|PF_X,c->st))return 0;
    c->valid=true;return 0;
}
static void *resolve(const struct effect_gate *g,int (**query)(int32_t)) {
    if(!g->path || g->path[0]!='/' || !g->directory)return NULL;
    struct identity id;if(!read_identity(g,&id))return NULL;
    int fd=open(g->path,O_RDONLY|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK);
    if(fd<0)return NULL;
    struct stat st;bool ok=!fstat(fd,&st) && protected_file(&st,g->owner) &&
        st.st_size==(off_t)id.size && file_image(fd,&id,&st);
    if(!ok) {close(fd);return NULL;}
    /* This never loads a DSO, executes its constructors, or opens a HAL. */
    void *ref=dlopen(g->path,RTLD_NOW|RTLD_LOCAL|RTLD_NOLOAD);
    if(!ref) {close(fd);return NULL;}
    void *aeli=dlsym(ref,"AELI"),*cap=dlsym(ref,EFFECT_CAPABILITY);Dl_info d;
    ok=aeli && cap && dladdr(aeli,&d) && d.dli_fname && !strcmp(d.dli_fname,g->path);
    if(ok) {
        struct loaded_check c={.gate=g,.id=&id,.st=&st,.base=(uintptr_t)d.dli_fbase,.aeli=aeli,.cap=cap};
        ok=defining(cap,g->path,c.base);
        if(ok) {dl_iterate_phdr(loaded,&c);ok=c.valid && c.canonical_count==1 && c.file_count==1;}
    }
    struct stat after,current;
    ok=ok && !fstat(fd,&after) && unchanged(&st,&after) && !lstat(g->path,&current) && unchanged(&st,&current);
    close(fd);
    if(!ok) {dlclose(ref);return NULL;}
    *query=(int (*)(int32_t))cap;return ref;
}
bool effect_can_isolate(struct effect_gate *g,int32_t io) {
    if(io<=0)return false;
    pthread_mutex_lock(&g->lock);int (*query)(int32_t)=g->query;pthread_mutex_unlock(&g->lock);
    if(!query) {
        int (*found)(int32_t)=NULL;void *ref=resolve(g,&found);
        if(!ref)return false;
        pthread_mutex_lock(&g->lock);
        if(!g->reference) {g->reference=ref;g->query=found;ref=NULL;}
        query=g->query;pthread_mutex_unlock(&g->lock);
        if(ref)dlclose(ref); /* Duplicate concurrent resolution; winning ref remains. */
    }
    /* No lock, including the cache lock, spans the external callback. */
    return query && query(io)==1;
}
