#define _GNU_SOURCE
#include "lease.h"
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
static uint32_t le32(const uint8_t *p) {
    uint32_t n=0;for(unsigned j=0;j<4;j++)n|=(uint32_t)p[j]<<(8*j);return n;
}
static uint64_t le64(const uint8_t *p) {
    uint64_t n=0;for(unsigned j=0;j<8;j++)n|=(uint64_t)p[j]<<(8*j);return n;
}
static int hex(char c) {
    if(c>='0' && c<='9')return c-'0';
    if(c>='a' && c<='f')return c-'a'+10;
    return -1;
}
static ssize_t snapshot(int fd,void *buffer,size_t size) {
    ssize_t n;do {n=pread(fd,buffer,size,0);}while(n<0 && errno==EINTR);return n;
}
int lease_init(struct lease_gate *g,const char *directory,uid_t owner) {
    *g=(struct lease_gate){.directory=directory,.owner=owner,.pid=(uint32_t)getpid()};
    int fd=open("/proc/sys/kernel/random/boot_id",O_RDONLY|O_CLOEXEC);
    if(fd<0)return -errno;
    char boot[38];ssize_t n=snapshot(fd,boot,sizeof(boot));close(fd);
    if(n!=37 || boot[36]!='\n')return -EINVAL;
    unsigned at=0;
    for(unsigned j=0;j<36;) {
        if(j==8 || j==13 || j==18 || j==23) {
            if(boot[j++]!='-')return -EINVAL;
            continue;
        }
        int a=hex(boot[j++]),b=hex(boot[j++]);
        if(a<0 || b<0 || at>=16)return -EINVAL;
        g->boot[at++]=(uint8_t)((a<<4)|b);
    }
    if(at!=16)return -EINVAL;
    fd=open("/proc/self/stat",O_RDONLY|O_CLOEXEC);
    if(fd<0)return -errno;
    char stat[2048];n=snapshot(fd,stat,sizeof(stat)-1);close(fd);
    if(n<=0 || n==(ssize_t)sizeof(stat)-1)return -EINVAL;
    stat[n]=0;char *p=strrchr(stat,')');
    if(!p || p[1]!=' ')return -EINVAL;
    p+=2;
    for(unsigned field=3;field<22;field++) {
        p=strchr(p,' ');if(!p)return -EINVAL;
        while(*p==' ')p++;
    }
    char *end;errno=0;unsigned long long ticks=strtoull(p,&end,10);
    if(errno || p==end || *end!=' ' || !ticks)return -EINVAL;
    g->start_ticks=ticks;g->initialized=true;return 0;
}
static bool read_lease(const struct lease_gate *g,uint8_t p[DELIVERY_LEASE_SIZE]) {
    int dir=open(g->directory,O_RDONLY|O_CLOEXEC|O_DIRECTORY|O_NOFOLLOW|O_NONBLOCK);
    if(dir<0)return false;
    struct stat st;
    if(fstat(dir,&st) || st.st_uid!=g->owner || (st.st_mode&022)) {close(dir);return false;}
    int fd=openat(dir,DELIVERY_LEASE_FILE,O_RDONLY|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK);
    close(dir);if(fd<0)return false;
    bool ok=!fstat(fd,&st) && S_ISREG(st.st_mode) && st.st_uid==g->owner &&
        !(st.st_mode&022) && st.st_nlink==1 && st.st_size==DELIVERY_LEASE_SIZE;
    uint8_t bytes[DELIVERY_LEASE_SIZE+1];
    if(ok)ok=snapshot(fd,bytes,sizeof(bytes))==DELIVERY_LEASE_SIZE;
    struct stat after;
    if(ok)ok=!fstat(fd,&after) && st.st_size==after.st_size &&
        st.st_mtim.tv_sec==after.st_mtim.tv_sec && st.st_mtim.tv_nsec==after.st_mtim.tv_nsec &&
        st.st_ctim.tv_sec==after.st_ctim.tv_sec && st.st_ctim.tv_nsec==after.st_ctim.tv_nsec;
    close(fd);if(ok)memcpy(p,bytes,DELIVERY_LEASE_SIZE);return ok;
}
bool lease_check(struct lease_gate *g,uint64_t now,bool *changed) {
    uint8_t p[DELIVERY_LEASE_SIZE];uint64_t generation=0,issued=0,expires=0;
    bool ok=g->initialized && now && read_lease(g,p);
    if(ok) {
        generation=le64(p+40);issued=le64(p+48);expires=le64(p+56);
        ok=!memcmp(p,"OIOMIC1\0",8) && le32(p+8)==g->pid && !le32(p+12) &&
            !memcmp(p+16,g->boot,16) && le64(p+32)==g->start_ticks && generation &&
            issued && issued<=now && expires>now && expires>issued &&
            expires-issued<=DELIVERY_LEASE_MAX_NS;
        if(ok && generation<g->generation)ok=false;
        if(ok && generation==g->generation)
            ok=g->allowed && now<g->expires_ns && issued>=g->issued_ns && expires>=g->expires_ns;
    }
    *changed=ok!=g->allowed || (ok && (generation!=g->generation || now>=g->expires_ns));
    g->allowed=ok;
    if(ok) {g->generation=generation;g->issued_ns=issued;g->expires_ns=expires;}
    return ok;
}
