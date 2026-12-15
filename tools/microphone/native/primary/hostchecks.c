#define _GNU_SOURCE
#include "hal_abi.h"
#include "sourceframes.h"
#include "tap.h"
#include "hosthooks.h"
#include "lease.h"
#include <assert.h>
#include <errno.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

int openio_mic_is_virtual_input(int32_t);
int delivery_test_image(const void *,size_t);
int delivery_test_memfd(const void *,size_t);
int delivery_test_swap(uintptr_t *,uintptr_t,uintptr_t);
static struct audio_device dev;
static struct mock_input physical;
static int opens,closes,creates,releases,mutes,ports,out_opens,out_closes,standbys,device_closes;
static atomic_bool muted;
static int main_token,aux_token,reopened_token,output_token;
static int pcm_calls,main_status,aux_status;
static bool skip_primary,also_aux;
static unsigned signal_mode;
static unsigned physical_delay_ms;
static char lease_directory[]="./lease-checks-XXXXXX";
static struct lease_gate lease_identity;
static uint64_t lease_generation;
static uint64_t now(void) {
    struct timespec t;assert(!clock_gettime(CLOCK_MONOTONIC,&t));
    return (uint64_t)t.tv_sec*1000000000u+(uint64_t)t.tv_nsec;
}
static void le16(uint8_t *p,uint16_t n){p[0]=(uint8_t)n;p[1]=(uint8_t)(n>>8);}
static void le32(uint8_t *p,uint32_t n){for(int i=0;i<4;i++)p[i]=(uint8_t)(n>>(8*i));}
static void le64(uint8_t *p,uint64_t n){for(int i=0;i<8;i++)p[i]=(uint8_t)(n>>(8*i));}
static void lease_bytes(uint8_t p[DELIVERY_LEASE_SIZE],uint64_t generation,uint64_t issued,uint64_t expires) {
    memset(p,0,DELIVERY_LEASE_SIZE);memcpy(p,"OIOMIC1\0",8);
    le32(p+8,lease_identity.pid);memcpy(p+16,lease_identity.boot,16);
    le64(p+32,lease_identity.start_ticks);le64(p+40,generation);
    le64(p+48,issued);le64(p+56,expires);
}
static void put_lease(const uint8_t *bytes,size_t size,mode_t mode) {
    int dir=open(lease_directory,O_RDONLY|O_DIRECTORY);assert(dir>=0);
    int fd=openat(dir,"next",O_CREAT|O_TRUNC|O_WRONLY|O_NOFOLLOW,0600);assert(fd>=0);
    assert(write(fd,bytes,size)==(ssize_t)size && !fchmod(fd,mode));close(fd);
    assert(!renameat(dir,"next",dir,DELIVERY_LEASE_FILE));close(dir);
}
static void remove_lease(void) {
    int dir=open(lease_directory,O_RDONLY|O_DIRECTORY);assert(dir>=0);
    assert(!unlinkat(dir,DELIVERY_LEASE_FILE,0));close(dir);
}
static void grant_lease(void) {
    uint8_t p[DELIVERY_LEASE_SIZE];uint64_t t=now();
    lease_bytes(p,++lease_generation,t,t+DELIVERY_LEASE_MAX_NS);
    put_lease(p,sizeof(p),0644);
}
static void lease_checks(void) {
    assert(mkdtemp(lease_directory));
    assert(!lease_init(&lease_identity,lease_directory,geteuid()));
    struct lease_gate g=lease_identity;bool changed=true;
    uint64_t t=now();uint8_t p[DELIVERY_LEASE_SIZE];
    assert(!lease_check(&g,t,&changed) && !changed); /* absent by default */
    lease_bytes(p,1,t,t+1000000000);put_lease(p,sizeof(p),0644);
    assert(lease_check(&g,t,&changed) && changed);
    assert(lease_check(&g,t+1,&changed) && !changed);
    lease_bytes(p,1,t+1,t+2000000000);put_lease(p,sizeof(p),0644);
    assert(lease_check(&g,t+2,&changed) && !changed); /* continuous renewal */
    remove_lease();assert(!lease_check(&g,t+3,&changed) && changed);
    put_lease(p,sizeof(p),0644);assert(!lease_check(&g,t+4,&changed)); /* no resurrection */
    lease_bytes(p,2,t,t+1000000000);put_lease(p,sizeof(p),0664);
    assert(!lease_check(&g,t+4,&changed)); /* writable by group */
    put_lease(p,sizeof(p),0644);assert(lease_check(&g,t+4,&changed) && changed);
    assert(!lease_check(&g,t+1000000000,&changed) && changed); /* exact expiry */
    for(unsigned j=0;j<8;j++) {
        lease_bytes(p,3,t,t+1000000000);
        if(j==0)p[0]^=1;
        if(j==1)p[8]^=1;
        if(j==2)p[12]=1;
        if(j==3)p[16]^=1;
        if(j==4)p[32]^=1;
        if(j==5)le64(p+40,0);
        if(j==6)le64(p+48,t+1);
        if(j==7)le64(p+56,t+DELIVERY_LEASE_MAX_NS+1);
        put_lease(p,sizeof(p),0644);assert(!lease_check(&g,t,&changed));
    }
    lease_bytes(p,3,t,t+1000000000);put_lease(p,sizeof(p)-1,0644);
    assert(!lease_check(&g,t,&changed));
    remove_lease();
    char link[256];assert(snprintf(link,sizeof(link),"%s/%s",lease_directory,DELIVERY_LEASE_FILE)>0);
    assert(!symlink("/dev/zero",link));assert(!lease_check(&g,t,&changed));remove_lease();
    assert(!mkfifo(link,0600));assert(!lease_check(&g,t,&changed));remove_lease();
    put_lease(p,sizeof(p),0644);
    g.owner=geteuid()==0?1:0;assert(!lease_check(&g,t,&changed));g.owner=geteuid();
    assert(!chmod(lease_directory,0777));assert(!lease_check(&g,t,&changed));
    assert(!chmod(lease_directory,0700));
    assert(lease_check(&g,t,&changed) && changed);
    lease_bytes(p,4,t,t+1000000000);put_lease(p,sizeof(p),0644);
    assert(lease_check(&g,t,&changed) && changed); /* new generation */
    lease_bytes(p,3,t,t+1000000000);put_lease(p,sizeof(p),0644);
    assert(!lease_check(&g,t,&changed) && changed); /* replay */
    remove_lease();
    puts("PASS lease: default closed, root ownership/mode, boot/PID/starttime, TTL, renewal, revoke/replay, symlink/FIFO");
}
static void wire(uint8_t p[SF_MAX],uint32_t flags,uint64_t seq,uint64_t t) {
    memset(p,0,SF_MAX);memcpy(p,"QPCM",4);le16(p+4,1);le16(p+6,SF_HEADER);
    le32(p+8,flags);le32(p+12,48000);le16(p+16,1);le16(p+18,1);
    le32(p+20,SF_FRAMES);le64(p+24,1);le64(p+32,seq);le64(p+40,t);
    for(unsigned i=0;i<SF_FRAMES;i++)le16(p+SF_HEADER+2*i,(uint16_t)(100+i));
}
static int stock_close(struct hw_device *d){assert(d==&dev.common);device_closes++;return 0;}
static int stock_open(struct audio_device *d,int32_t io,uint32_t device,
        struct audio_config *c,struct input **out,uint32_t flags,const char *address,int32_t source){
    assert(d==&dev);assert(io==110);assert(device==BUILTIN);
    assert(c->channels==INDEX16 && c->rate==48000 && c->format==PCM16);
    assert(!flags && !*address && source==1);opens++;*out=&physical.api;return 0;
}
static void stock_input_close(struct audio_device *d,struct input *s){
    assert(d==&dev && s==&physical.api);closes++;
}
static size_t stock_size(const struct audio_device *d,const struct audio_config *c){
    assert(d==&dev && c->channels==INDEX16);return 3072*32;
}
static int stock_mute(struct audio_device *d,bool m){assert(d==&dev);atomic_store(&muted,m);mutes++;return 0;}
static int stock_get_mute(const struct audio_device *d,bool *m){assert(d==&dev);*m=atomic_load(&muted);return 0;}
static int stock_standby(struct stream *s) {
    assert(s==&physical.api.common);physical.pcm=NULL;standbys++;return 0;
}
static int stock_output_open(struct audio_device *d,int32_t io,uint32_t device,uint32_t flags,
                            struct audio_config *c,void **out,const char *address) {
    assert(d==&dev && io==210 && device==2 && flags==2 && c && !*address);
    *out=&output_token;out_opens++;return 0;
}
static void stock_output_close(struct audio_device *d,void *s) {
    assert(d==&dev && s==&output_token);out_closes++;
}
static int16_t sample(size_t i,unsigned c) {
    if(signal_mode==1)return 1000;
    if(signal_mode==2 || signal_mode==3)
        return (int16_t)(1000*sin(2*3.141592653589793*(signal_mode==2?1000:12000)*i/48000));
    return (int16_t)(100+(i%100)*16+c);
}
static int actual_pcm(void *pcm,void *out,unsigned bytes) {
    pcm_calls++;
    if(pcm==&aux_token) {
        if(aux_status) {errno=EAGAIN;return aux_status;}
        memset(out,0x6d,bytes);errno=ERANGE;return 0;
    }
    assert(pcm==&main_token || pcm==&reopened_token);
    if(physical_delay_ms) {
        struct timespec pause={.tv_nsec=(long)physical_delay_ms*1000000};
        nanosleep(&pause,NULL);
    }
    if(main_status) {errno=EIO;return main_status;}
    uint8_t *b=out;
    for(unsigned i=0;i<bytes/2;i++)le16(b+2*i,(uint16_t)sample(i/16,i%16));
    errno=EDOM;return 0;
}
static ssize_t stock_read(struct input *s,void *buffer,size_t bytes) {
    assert(s==&physical.api);
    if(!physical.pcm)physical.pcm=&main_token; /* lazy first read */
    if(also_aux) {
        uint8_t aux[64];memset(aux,0,sizeof(aux));
        int rc=delivery_test_pcm(&aux_token,aux,sizeof(aux));
        assert(rc==aux_status);
        if(!rc)for(unsigned i=0;i<sizeof(aux);i++)assert(aux[i]==0x6d);
    }
    if(!skip_primary) {
        int rc=delivery_test_pcm(physical.pcm,buffer,(unsigned)bytes);
        assert(rc==main_status && errno==(rc?EIO:EDOM));
        if(!rc) {
            /* Stand in for HAL processing after pcm_read; tap must remain raw. */
            uint8_t *p=buffer;
            for(size_t i=0;i<bytes;i++)p[i]^=0x55;
        }
    }
    /* Vendor-like: returns a positive byte count even after low-level error. */
    return (ssize_t)bytes;
}
static void produce_frames(size_t frames) {
    int16_t b[3072*16];assert(frames<=3072);size_t bytes=frames*32;
    memset(b,0x2a,bytes);int calls=pcm_calls;
    assert(physical.api.read(&physical.api,b,bytes)==(ssize_t)bytes);
    assert(pcm_calls==calls+(skip_primary?0:1)+(also_aux?1:0));
    uint8_t *p=(uint8_t *)b;
    for(size_t i=0;i<frames*16;i++) {
        uint16_t expected=(uint16_t)sample(i/16,i%16)^0x5555u;
        if(main_status || skip_primary)expected=0x2a2a;
        assert(p[2*i]==(uint8_t)expected && p[2*i+1]==(uint8_t)(expected>>8));
    }
}
static void produce(void) {produce_frames(480);}
static int stock_patch(struct audio_device *d,unsigned ns,const struct port_config *s,
        unsigned nt,const struct port_config *t,int32_t *h){
    assert(d==&dev && ns==1 && nt==1 && s && t);creates++;
    if(!*h)*h=(s->type==2 && s->role==1)?8:7;return 0;
}
static int stock_release(struct audio_device *d,int32_t h){assert(d==&dev && (h==7 || h==8));releases++;return 0;}
static int stock_port(struct audio_device *d,const struct port_config *p){assert(d==&dev && p);ports++;return 0;}
static void decoder_checks(void) {
    uint8_t p[SF_MAX];int16_t out[SF_FRAMES];struct sourceframes s={0};
    uint64_t t=now();wire(p,1,0,t);
    assert(sf_decode(&s,p,sizeof(p),t,0)==1); /* sequence starts at zero */
    assert(sf_take(&s,out,123,t,0)==123 && out[0]==100 && out[122]==222);
    assert(sf_take(&s,out,480,t,0)==357 && out[0]==223);
    assert(sf_take(&s,out,1,t,0)==0);
    assert(sf_decode(&s,p,sizeof(p),t,0)==-1); /* replay */
    wire(p,1,1,t);assert(sf_decode(&s,p,sizeof(p),t+SF_AGE_NS+1,0)==-1);
    wire(p,1,1,t+1);assert(sf_decode(&s,p,sizeof(p),t,0)==-1); /* future */
    wire(p,1,1,t);assert(sf_decode(&s,p,sizeof(p),t,t+1)==-1); /* mute boundary */
    for(uint32_t flag=2;flag<=128;flag*=2)if(flag!=8 && flag!=32) {
        sf_clear(&s);wire(p,1|flag,0,t);
        assert(sf_decode(&s,p,sizeof(p),t,0)==0 && sf_take(&s,out,480,t,0)==0);
    }
    sf_clear(&s);wire(p,1,0,t);p[60]=1;
    assert(sf_decode(&s,p,sizeof(p),t,0)==-1);
    wire(p,1,0,t);assert(sf_decode(&s,p,sizeof(p)-1,t,0)==-1);
    le32(p+20,481);assert(sf_decode(&s,p,sizeof(p),t,0)==-1);
    for(unsigned i=0;i<10000;i++) { /* bounded parser under sanitizers */
        wire(p,1,i,t);p[i%SF_MAX]^=(uint8_t)i;
        (void)sf_decode(&s,p,i%SF_MAX,t,0);
    }
    puts("PASS historical IPC decoder (not linked into HAL): partial blocks, seq0, replay, age, mute, malformed packets");
}
static void zero_read(struct input *v) {
    int16_t b[480];memset(b,0x5a,sizeof(b));uint64_t t=now();
    assert(v->read(v,b,sizeof(b))==sizeof(b));
    assert(now()-t>=8000000 && now()-t<250000000);
    for(unsigned i=0;i<480;i++)assert(!b[i]);
}
static void *mute_worker(void *arg) {
    (void)arg;
    struct timespec t={.tv_nsec=2000000};nanosleep(&t,NULL);
    assert(!dev.set_mic_mute(&dev,true));return NULL;
}
static void *error_worker(void *arg) {
    (void)arg;struct timespec t={.tv_nsec=2000000};nanosleep(&t,NULL);
    main_status=-EIO;produce();return NULL;
}
static void *producer_worker(void *arg) {(void)arg;produce_frames(3072);return NULL;}
static void *lease_worker(void *arg) {
    (void)arg;struct timespec pause={.tv_nsec=2000000};nanosleep(&pause,NULL);
    remove_lease();return NULL;
}
static void tap_checks(void) {
    struct tap t=TAP_INITIALIZER;
    int16_t raw[480*16],out[480];
    for(unsigned i=0;i<480*16;i++)raw[i]=sample(i/16,i%16);
    tap_block(&t,false);unsigned e=atomic_load(&t.epoch),got;
    assert(tap_publish(&t,raw,480,3,e,1000000000));
    assert(tap_take(&t,out,480,1000000000,&got,NULL)==480 && got==e);
    for(unsigned i=0;i<480;i++)assert(out[i]==sample(i,3));
    assert(tap_publish(&t,raw,480,0,e,1000000000));
    assert(!pthread_mutex_lock(&t.lock));
    assert(!tap_publish(&t,raw,480,0,e,1000000000)); /* trylock contention */
    assert(atomic_load(&t.epoch)!=e);
    assert(!pthread_mutex_unlock(&t.lock));
    assert(!tap_take(&t,out,480,1000000000,&got,NULL));
    e=atomic_load(&t.epoch);
    assert(tap_publish(&t,raw,480,0,e,1000000000));
    assert(!tap_take(&t,out,480,1000000001+TAP_STALE_NS,&got,NULL));
    assert(!tap_current(&t,e,1000000001+TAP_STALE_NS));
    e=atomic_load(&t.epoch);
    for(int i=0;i<9;i++) {
        assert(tap_publish(&t,raw,480,0,e,2000000000));
        e=atomic_load(&t.epoch);
    }
    assert(t.count==480); /* bounded overflow retains only the newest block */
    tap_invalidate(&t);assert(!tap_current(&t,e,2000000000));
    assert(!tap_publish(&t,raw,480,0,e,2000000000)); /* old in-flight epoch */
    tap_block(&t,true);e=atomic_load(&t.epoch);
    assert(!tap_publish(&t,raw,480,0,e,2000000000));
    pthread_mutex_destroy(&t.lock);
    puts("PASS ring: channel stride, bounded overflow, stale, trylock contention, in-flight invalidation");
}
static void loader_checks(void) {
    const char *path="build/audio.primary.stock.so";
    FILE *f=fopen(path,"rb");assert(f);
    assert(!fseek(f,0,SEEK_END));long size=ftell(f);assert(size==305556);rewind(f);
    uint8_t *bytes=malloc((size_t)size);assert(bytes);
    assert(fread(bytes,1,(size_t)size,f)==(size_t)size);fclose(f);
    assert(!delivery_test_image(bytes,(size_t)size));
    assert(delivery_test_image(bytes,(size_t)size-1)==-EINVAL);
    bytes[4]=2;assert(delivery_test_image(bytes,(size_t)size)==-EINVAL);bytes[4]=1;
    /* Locate BuildID by exact note bytes, then verify identity mismatch fails. */
    const uint8_t id[]={0x51,0xbf,0xf1,0x88,0x34,0x5e,0x57,0x25,
        0xbb,0xc6,0x93,0x3f,0x9b,0x89,0xe2,0xe3};
    uint8_t *note=memmem(bytes,(size_t)size,id,sizeof(id));assert(note);
    note[0]^=1;assert(delivery_test_image(bytes,(size_t)size)==-EINVAL);note[0]^=1;
    unsigned changed=0;
    for(size_t i=0;i+8<(size_t)size;i+=4) {
        if(!memcmp(bytes+i,"\x54\x8a\x04\x00\x16\x68\x00\x00",8)) {
            bytes[i+4]=0;assert(delivery_test_image(bytes,(size_t)size)==-EINVAL);
            bytes[i+4]=0x16;changed++;
        }
    }
    assert(changed==1 && !delivery_test_image(bytes,(size_t)size));
    int mem=delivery_test_memfd(bytes,(size_t)size);assert(mem>=0);
    int seals=F_SEAL_WRITE|F_SEAL_GROW|F_SEAL_SHRINK|F_SEAL_SEAL;
    assert((fcntl(mem,F_GET_SEALS)&seals)==seals);
    assert(write(mem,bytes,1)==-1 && errno==EPERM);
    assert(ftruncate(mem,size+1)==-1 && errno==EPERM);
    const void *sealed=mmap(NULL,(size_t)size,PROT_READ,MAP_PRIVATE,mem,0);
    assert(sealed!=MAP_FAILED && !memcmp(sealed,bytes,(size_t)size));
    assert(!delivery_test_image(sealed,(size_t)size));
    munmap((void *)sealed,(size_t)size);close(mem);
    bytes[10000]^=1;
    assert(delivery_test_memfd(bytes,(size_t)size)==-EINVAL);bytes[10000]^=1;
    free(bytes);
    uintptr_t *page=mmap(NULL,4096,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
    assert(page!=MAP_FAILED);page[0]=0x1234;page[1]=0xaaaa;
    assert(delivery_test_swap(page,0x1234,0x5678)==-EINVAL); /* must be read-only */
    assert(!mprotect(page,4096,PROT_READ));
    assert(delivery_test_swap(page,0x9999,0x5678)==-EINVAL && page[0]==0x1234);
    assert(!delivery_test_swap(page,0x1234,0x5678) && page[0]==0x5678 && page[1]==0xaaaa);
    /* A second swap requires the restored read-only mapping again. */
    assert(!delivery_test_swap(page,0x5678,0x1234) && page[1]==0xaaaa);
    assert(!munmap(page,4096));
    puts("PASS loader: full SHA256/pinned ARM ELF, sealed immutable memfd, mock GOT word, RO restore");
}
static double rms(const int16_t *p,size_t n) {
    double sum=0;for(size_t i=0;i<n;i++)sum+=(double)p[i]*p[i];return sqrt(sum/n);
}
static void setup_hal(void) {
    physical=(struct mock_input){.api={.common={.standby=stock_standby},.read=stock_read},
        .config={16,48000,3072,4,0}};
    delivery_test_reader(actual_pcm);
    delivery_test_lease_directory(lease_directory);
    dev=(struct audio_device){.common={.tag=HW_DEVICE_TAG,.version=0x300,.close=stock_close},
        .set_mic_mute=stock_mute,.get_mic_mute=stock_get_mute,
        .get_input_buffer_size=stock_size,.open_input_stream=stock_open,
        .close_input_stream=stock_input_close,.create_audio_patch=stock_patch,
        .release_audio_patch=stock_release,.set_audio_port_config=stock_port,
        .open_output_stream=stock_output_open,.close_output_stream=stock_output_close};
    assert(!delivery_attach(&dev));
}
static struct effect_gate good_gate=EFFECT_GATE_INITIALIZER(NULL,lease_directory,0);
static char good_path[4096];
static void effect_identity(const char *name,mode_t mode) {
    char path[256];assert(snprintf(path,sizeof(path),"build/effect.%s.identity",name)>0);
    int fd=open(path,O_RDONLY);assert(fd>=0);uint8_t p[EFFECT_IDENTITY_SIZE];
    assert(read(fd,p,sizeof(p))==sizeof(p));close(fd);
    int dir=open(lease_directory,O_RDONLY|O_DIRECTORY);assert(dir>=0);
    fd=openat(dir,"effect.next",O_CREAT|O_TRUNC|O_WRONLY|O_NOFOLLOW,0600);assert(fd>=0);
    assert(write(fd,p,sizeof(p))==sizeof(p) && !fchmod(fd,mode));close(fd);
    assert(!renameat(dir,"effect.next",dir,EFFECT_IDENTITY_FILE));close(dir);
}
static void admission_fails(void) {
    struct audio_config c={48000,MONO,PCM16};struct input *out=(void *)(uintptr_t)1;
    int before=opens;
    assert(dev.open_input_stream(&dev,140,BUILTIN,&c,&out,0,"",1)==-ENODEV);
    assert(!out && !openio_mic_is_virtual_input(140) && opens==before && c.channels==MONO);
}
static void copy_fixture(const char *from,const char *to) {
    int in=open(from,O_RDONLY),out=open(to,O_CREAT|O_TRUNC|O_WRONLY|O_NOFOLLOW,0644);
    assert(in>=0 && out>=0);uint8_t block[4096];ssize_t n;
    while((n=read(in,block,sizeof(block)))>0)assert(write(out,block,(size_t)n)==n);
    assert(!n);close(in);close(out);
}
static pthread_mutex_t probe_lock=PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t probe_condition=PTHREAD_COND_INITIALIZER;
static bool probe_wait,probe_entered,probe_resume;
static struct input *admitted;
static void observe_probe(int32_t io) {
    assert(io==140 && openio_mic_is_virtual_input(io)==1 && !admitted);
    /* These reenter admin/gate/stream lifecycle. Holding any of those locks
     * across the effect callback would deadlock the timed build subprocess. */
    assert(dev.common.close(&dev.common)==-EBUSY);
    assert(!dev.set_mic_mute(&dev,false));
    pthread_mutex_lock(&probe_lock);
    probe_entered=true;pthread_cond_broadcast(&probe_condition);
    while(probe_wait && !probe_resume)pthread_cond_wait(&probe_condition,&probe_lock);
    pthread_mutex_unlock(&probe_lock);
}
static void *open_pending(void *arg) {
    (void)arg;struct audio_config c={48000,MONO,PCM16};
    assert(!dev.open_input_stream(&dev,140,BUILTIN,&c,&admitted,0,"",1));return NULL;
}
static void admission_checks(void) {
    setup_hal();assert(realpath("build/effect.good.so",good_path));
    good_gate.path=good_path;good_gate.owner=geteuid();delivery_test_effect_gate(&good_gate);
    /* No identity/no loaded effect. Repeated failures do not consume tombstones. */
    for(unsigned j=0;j<70;j++)admission_fails();
    effect_identity("good",0644);admission_fails();
    assert(!dlopen(good_path,RTLD_NOW|RTLD_LOCAL|RTLD_NOLOAD));
    for(unsigned j=0;j<3;j++) {
        const char *name=j==0?"stock":j==1?"badapi":"foreign";
        char path[4096],relative[256];
        assert(snprintf(relative,sizeof(relative),"build/effect.%s.so",name)>0 && realpath(relative,path));
        struct effect_gate rejected=EFFECT_GATE_INITIALIZER(path,lease_directory,geteuid());
        effect_identity(name,0644);void *ref=dlopen(path,RTLD_NOW|RTLD_LOCAL);assert(ref);
        delivery_test_effect_gate(&rejected);admission_fails();
        assert(!rejected.reference);dlclose(ref);pthread_mutex_destroy(&rejected.lock);
    }
    delivery_test_effect_gate(&good_gate);
    /* A path and BuildID may still match after a bind/rename while the loader
     * retains the old inode. Reject before trusting any callback from it. */
    char stale[4096],replacement[4096],absolute[4096];
    assert(snprintf(stale,sizeof(stale),"%s/stale.so",lease_directory)>0);
    assert(snprintf(replacement,sizeof(replacement),"%s/replacement.so",lease_directory)>0);
    copy_fixture(good_path,stale);assert(realpath(stale,absolute));
    void *stale_ref=dlopen(absolute,RTLD_NOW|RTLD_LOCAL);assert(stale_ref);
    copy_fixture(good_path,replacement);assert(!rename(replacement,stale));
    struct effect_gate stale_gate=EFFECT_GATE_INITIALIZER(absolute,lease_directory,geteuid());
    effect_identity("good",0644);delivery_test_effect_gate(&stale_gate);admission_fails();
    assert(!stale_gate.reference);dlclose(stale_ref);pthread_mutex_destroy(&stale_gate.lock);
    assert(!unlink(stale));delivery_test_effect_gate(&good_gate);
    void *ref=dlopen(good_path,RTLD_NOW|RTLD_LOCAL);assert(ref);
    void (*control)(int (*)(int32_t),void (*)(int32_t),int)=dlsym(ref,"delivery_mock_control");assert(control);
    control(openio_mic_is_virtual_input,observe_probe,1);
    effect_identity("stock",0644);admission_fails(); /* approved bytes mismatch */
    effect_identity("good",0664);admission_fails(); /* writable identity */
    effect_identity("good",0644);
    for(unsigned j=0;j<3;j++) {
        control(openio_mic_is_virtual_input,observe_probe,j==0?0:j==1?2:-EIO);
        admission_fails();
    }
    assert(good_gate.reference); /* Even a false capability retains exact DSO. */
    control(openio_mic_is_virtual_input,observe_probe,1);
    probe_wait=true;probe_entered=probe_resume=false;pthread_t thread;
    assert(!pthread_create(&thread,NULL,open_pending,NULL));
    pthread_mutex_lock(&probe_lock);
    while(!probe_entered)pthread_cond_wait(&probe_condition,&probe_lock);
    pthread_mutex_unlock(&probe_lock);
    assert(!admitted && openio_mic_is_virtual_input(140) && !opens && !device_closes);
    assert(dev.common.close(&dev.common)==-EBUSY);
    struct audio_config c={48000,MONO,PCM16};struct input *other=NULL;
    assert(dev.open_input_stream(&dev,141,BUILTIN,&c,&other,0,"",1)==-EBUSY && !other);
    struct port_config src={.role=1,.type=1,.ext.device.type=BUILTIN};
    struct port_config dst={.role=2,.type=2,.ext.mix.handle=140};int32_t patch=0;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&patch)==-EINVAL && !creates && !patch);
    strcpy(src.ext.device.address,"bottom");
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&patch)==-EINVAL && !creates && !patch);
    assert(dev.set_audio_port_config(&dev,&dst)==-ENOSYS && !ports);
    assert(!dev.set_mic_mute(&dev,false));
    pthread_mutex_lock(&probe_lock);probe_resume=true;pthread_cond_broadcast(&probe_condition);
    pthread_mutex_unlock(&probe_lock);assert(!pthread_join(thread,NULL));
    assert(admitted && !opens && !closes && !creates && openio_mic_is_virtual_input(140));
    dev.close_input_stream(&dev,admitted);admitted=NULL;
    assert(!openio_mic_is_virtual_input(140) && !closes);
    /* A committed handle is tombstoned; failed attempts of the same handle were not. */
    assert(dev.open_input_stream(&dev,140,BUILTIN,&c,&other,0,"",1)==-EINVAL && !other);
    control(openio_mic_is_virtual_input,NULL,1);dlclose(ref); /* primary retains its own reference */
    assert(!dev.common.close(&dev.common) && device_closes==1);
    mutes=0;device_closes=0;
    puts("PASS effect admission: absent/unloaded/stock-only/foreign capability/bad ABI/hash/mode/stale inode fail before output; no stock mono");
    puts("PASS pending admission: reentrant query/admin callbacks, concurrent device-close busy, patch isolation, retry/tombstone budget, commit");
}
static void patch_address_checks(const struct port_config *source,const struct port_config *sink) {
    struct port_config src=*source,dst=*sink;
    const char *rejected[]={"top","remote4","Bottom","botto","ottom","xbottom","bottomx","bottom ","bottom/"};
    int32_t h=0;
    for(unsigned active=0;active<2;active++) {
        for(size_t i=0;i<sizeof(rejected)/sizeof(rejected[0]);i++) {
            memset(src.ext.device.address,0,sizeof(src.ext.device.address));
            strcpy(src.ext.device.address,rejected[i]);
            int32_t before=h;unsigned stamp=delivery_test_epoch();
            assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&h)==-EINVAL);
            assert(h==before && delivery_test_epoch()==stamp && !creates);
        }
        if(!active) {
            strcpy(src.ext.device.address,"bottom");
            assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&h) && h && !creates);
        }
    }
    /* Exact C strings accept unspecified bytes after their terminator. */
    memset(src.ext.device.address,'x',sizeof(src.ext.device.address));
    memcpy(src.ext.device.address,"bottom",sizeof("bottom"));
    int32_t saved=h;
    assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&h) && h==saved && !creates);
    src.ext.device.address[0]=0;
    assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&h) && h==saved && !creates);
    /* The fixed-width address ends at an inaccessible page: no terminator or
     * readable byte exists beyond the field, even for a matching prefix. */
    long page=sysconf(_SC_PAGESIZE);assert(page>=(long)sizeof(src));
    uint8_t *pages=mmap(NULL,(size_t)page*2,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
    assert(pages!=MAP_FAILED && !mprotect(pages+page,(size_t)page,PROT_NONE));
    struct port_config *bounded=(void *)(pages+page-sizeof(src));*bounded=src;
    memset(bounded->ext.device.address,'x',sizeof(bounded->ext.device.address));
    memcpy(bounded->ext.device.address,"bottom",sizeof("bottom")-1);
    unsigned stamp=delivery_test_epoch();
    assert(dev.create_audio_patch(&dev,1,bounded,1,&dst,&h)==-EINVAL);
    assert(h==saved && delivery_test_epoch()==stamp && !creates);
    assert(!munmap(pages,(size_t)page*2));
    /* The address exception must retain the device, roles, counts and patch
     * ownership checks. Other format/rate/source handling is unchanged. */
    strcpy(src.ext.device.address,"bottom");
    src.ext.device.type=UINT32_C(0x82000000);
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&h)==-EINVAL);
    src.ext.device.type=BUILTIN;src.role=2;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&h)==-EINVAL);
    src.role=1;src.type=0;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&h)==-EINVAL);
    src.type=1;dst.role=1;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&h)==-EINVAL);
    dst.role=2;dst.ext.mix.handle++;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&h)==-EINVAL);
    dst=*sink;dst.type=0;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&h)==-EINVAL);
    dst=*sink;
    assert(dev.create_audio_patch(&dev,0,NULL,1,&dst,&h)==-EINVAL);
    assert(dev.create_audio_patch(&dev,1,&src,0,NULL,&h)==-EINVAL);
    int32_t wrong=h+1;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&wrong)==-EINVAL && wrong==h+1);
    assert(h==saved && !creates && !releases);
    assert(!dev.release_audio_patch(&dev,h) && !releases);
    puts("PASS patch address: empty/exact bottom only; other/case/prefix/suffix/nonterminated rejected; bounded field; device/role/I/O/count/patch guards retained");
}
static void hal_checks(void) {
    setup_hal();
    struct audio_config c={48000,INDEX16,PCM16};struct input *original=NULL,*v=NULL,*extra=NULL;
    assert(!dev.open_input_stream(&dev,110,BUILTIN,&c,&original,0,"",1));
    assert(original==&physical.api && opens==1 && dev.get_input_buffer_size(&dev,&c)==98304);
    assert(dev.open_input_stream(&dev,112,BUILTIN,&c,&extra,0,"",1)==-EBUSY && opens==1);
    c.channels=MONO;
    assert(dev.open_input_stream(&dev,120,BUILTIN,&c,&extra,0,"bottom",1)==-EINVAL && !extra && opens==1);
    assert(!openio_mic_is_virtual_input(120));
    assert(!dev.open_input_stream(&dev,120,BUILTIN,&c,&v,0,"",1));
    assert(v!=original && opens==1 && c.channels==MONO);
    assert(v->common.get_channels(&v->common)==MONO && v->common.get_sample_rate(&v->common)==48000);
    assert(v->common.get_device(&v->common)==BUILTIN);
    assert(!v->common.set_device(&v->common,BUILTIN));
    assert(v->common.set_device(&v->common,0)==-EINVAL);
    assert(dev.get_input_buffer_size(&dev,&c)==960);
    assert(dev.open_input_stream(&dev,122,BUILTIN,&c,&extra,0,"",1)==-EBUSY);
    assert(openio_mic_is_virtual_input(120)==1 && !openio_mic_is_virtual_input(110));
    assert(!openio_mic_is_virtual_input(210) && !openio_mic_is_virtual_input(-1));
    void *output=NULL;
    assert(dev.open_output_stream==stock_output_open && dev.close_output_stream==stock_output_close);
    assert(!dev.open_output_stream(&dev,210,2,2,&c,&output,"") && output==&output_token);
    struct port_config src={.role=1,.type=1,.ext.device.type=BUILTIN};
    struct port_config dst={.role=2,.type=2,.ext.mix.handle=120};
    patch_address_checks(&src,&dst);
    strcpy(src.ext.device.address,"bottom");
    int32_t h=0;assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&h) && h && creates==0);
    /* Independent HIDL callback indices, rather than named C member dispatch.
     * The previous short table placed the live patch handle at metadata slot23. */
    void (*notify)(struct input *,const struct sink_metadata *)=NULL;
    memcpy(&notify,(uint8_t *)v+23*sizeof(void (*)(void)),sizeof(notify));
    assert(notify && notify==v->update_sink_metadata);
    struct sink_metadata metadata={0,NULL};
    unsigned before_metadata=delivery_test_epoch();
    notify(v,&metadata);notify(v,NULL);
    assert(before_metadata==delivery_test_epoch());
    size_t mic_count=1;
    assert(v->get_active_microphones(v,NULL,&mic_count)==-ENOSYS && mic_count==0);
    assert(!v->start && !v->stop && !v->create_mmap_buffer && !v->get_mmap_position);
    assert(!creates && !releases && opens==1);
    assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&h) && creates==0);
    assert(dev.set_audio_port_config(&dev,&dst)==-ENOSYS && ports==0);
    dst.role=1;int32_t bad=0;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&bad)==-EINVAL && creates==0);
    dst.role=2;dst.ext.mix.handle=110;int32_t stockh=0;
    assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&stockh) && stockh==7 && creates==1);
    assert(!dev.set_audio_port_config(&dev,&dst) && ports==1);
    struct port_config osrc={.role=1,.type=2,.ext.mix.handle=210};
    struct port_config odst={.role=2,.type=1,.ext.device.type=2};int32_t oh=0;
    assert(!dev.create_audio_patch(&dev,1,&osrc,1,&odst,&oh) && oh==8 && creates==2);
    produce();zero_read(v); /* default closed despite successful physical PCM */
    grant_lease();zero_read(v); /* opening gate cannot resurrect pre-grant PCM */
    assert(!original->common.standby(&original->common));
    standbys=0;produce(); /* first lazy handle after reopening is mirrored */
    int16_t b[480];
    assert(v->read(v,b,sizeof(b))==sizeof(b));
    for(unsigned i=0;i<480;i++)assert(b[i]==sample(i,0));
    produce();pthread_t lease_thread;
    assert(!pthread_create(&lease_thread,NULL,lease_worker,NULL));
    zero_read(v);assert(!pthread_join(lease_thread,NULL));
    grant_lease();zero_read(v);produce();
    assert(v->read(v,b,sizeof(b))==sizeof(b));
    for(unsigned i=0;i<480;i++)assert(b[i]==sample(i,0));
    also_aux=true;aux_status=-EAGAIN;produce();
    assert(v->read(v,b,sizeof(b))==sizeof(b));
    for(unsigned i=0;i<480;i++)assert(b[i]==sample(i,0));
    aux_status=0;also_aux=false;
    produce();main_status=-EIO;produce();zero_read(v); /* positive HAL return, stale buffer */
    main_status=0;produce();skip_primary=true;produce();zero_read(v);skip_primary=false;
    physical.pcm=&reopened_token;produce();
    assert(v->read(v,b,sizeof(b))==sizeof(b));
    for(unsigned i=0;i<480;i++)assert(b[i]==sample(i,0));
    produce();assert(!original->common.standby(&original->common));zero_read(v);
    assert(standbys==1);
    physical.config[4]=1;produce();zero_read(v);physical.config[4]=0;
    produce();delivery_test_switch(1);zero_read(v);
    delivery_test_switch(-1);produce();zero_read(v);
    delivery_test_switch(0);zero_read(v); /* reopening gate cannot resurrect old PCM */
    produce();
    assert(v->read(v,b,sizeof(b))==sizeof(b));
    for(unsigned i=0;i<480;i++)assert(b[i]==sample(i,0));
    produce();
    pthread_t failure;assert(!pthread_create(&failure,NULL,error_worker,NULL));
    zero_read(v);assert(!pthread_join(failure,NULL));main_status=0;
    produce();
    pthread_t thread;assert(!pthread_create(&thread,NULL,mute_worker,NULL));
    zero_read(v);assert(!pthread_join(thread,NULL));
    assert(mutes==1 && atomic_load(&muted) && opens==1 && creates==2 && closes==0);
    assert(!dev.set_mic_mute(&dev,false));
    assert(!v->common.standby(&v->common));
    zero_read(v); /* missing producer: paced zeros */
    physical_delay_ms=64;pthread_t producer;
    assert(!pthread_create(&producer,NULL,producer_worker,NULL));
    zero_read(v);zero_read(v);zero_read(v);zero_read(v);zero_read(v);
    assert(!pthread_join(producer,NULL));physical_delay_ms=0;
    for(unsigned j=0;j<6;j++) {
        assert(v->read(v,b,sizeof(b))==sizeof(b));
        for(unsigned i=0;i<480;i++)assert(b[i]==sample(j*480+i,0));
    }
    assert(!dev.release_audio_patch(&dev,h) && releases==0);
    dst.ext.mix.handle=120;h=0;
    assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&h));
    dev.close_input_stream(&dev,v);
    assert(closes==0 && opens==1 && creates==2 && !openio_mic_is_virtual_input(120));
    assert(!dev.release_audio_patch(&dev,h) && releases==0); /* late release */
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&h)==-EINVAL && creates==2);
    c.rate=16000;v=NULL;
    assert(!dev.open_input_stream(&dev,130,BUILTIN,&c,&v,0,"",1));
    assert(openio_mic_is_virtual_input(130) && !openio_mic_is_virtual_input(120));
    dst.ext.mix.handle=130;int32_t h16=0;
    assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&h16));
    signal_mode=1;produce();int16_t b16[160];
    assert(v->read(v,b16,160)==160 && v->read(v,b16+80,160)==160);
    for(unsigned i=24;i<160;i++)assert(b16[i]>=999 && b16[i]<=1000);
    signal_mode=2;assert(!v->common.standby(&v->common));produce();
    assert(v->read(v,b16,sizeof(b16))==sizeof(b16));double pass=rms(b16+24,136);
    signal_mode=3;assert(!v->common.standby(&v->common));produce();
    assert(v->read(v,b16,sizeof(b16))==sizeof(b16));double stop=rms(b16+24,136);
    assert(pass>650 && stop<10); /* meaningful anti-alias check, not skip-every-third */
    main_status=-EIO;produce();zero_read(v);main_status=0;signal_mode=0;
    assert(!dev.release_audio_patch(&dev,h16));dev.close_input_stream(&dev,v);
    assert(!openio_mic_is_virtual_input(130));
    /* Each dialog opens a new input. Patch handles can also accumulate faster
     * than inputs when Android reconnects an existing track. */
    int32_t first_patch=0;
    for(int32_t i=0;i<512;i++) {
        int32_t io=1000+8*(i^1); /* permit out-of-order opens */
        assert(!dev.open_input_stream(&dev,io,BUILTIN,&c,&v,0,"",1));
        dst.ext.mix.handle=io;
        for(unsigned j=0;j<3;j++) {
            int32_t patch=0;
            assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&patch));
            if(!first_patch)first_patch=patch;
            assert(!dev.release_audio_patch(&dev,patch));
        }
        dev.close_input_stream(&dev,v);
    }
    assert(!dev.release_audio_patch(&dev,first_patch) && !releases);
    dst.ext.mix.handle=1008;
    int32_t stale=0;
    assert(dev.create_audio_patch(&dev,1,&src,1,&dst,&stale)==-EINVAL && creates==2);
    assert(dev.open_input_stream(&dev,1008,BUILTIN,&c,&extra,0,"",1)==-EINVAL && !extra);
    assert(dev.set_audio_port_config(&dev,&dst)==-ENOSYS);
    dst.ext.mix.handle=1009;
    assert(!dev.set_audio_port_config(&dev,&dst) && ports==2);
    puts("PASS 512 mono recordings, 1536 patch cycles, late callbacks isolated and intervening stock handles forwarded");
    /* Real usage: the writer renews the same generation during TTS while only
     * the index16 producer remains. Reopening after the cached five-second
     * deadline must observe those renewals without weakening revoke/replay. */
    grant_lease();
    signal_mode=1;
    for(unsigned cycle=0;cycle<3;cycle++) {
        physical_delay_ms=64;
        uint64_t until=now()+UINT64_C(6100000000),renew=0;
        while(now()<until) {
            uint64_t t=now();
            if(t>=renew) {
                uint8_t lease[DELIVERY_LEASE_SIZE];
                lease_bytes(lease,lease_generation,t,t+DELIVERY_LEASE_MAX_NS);
                put_lease(lease,sizeof(lease),0644);
                renew=t+UINT64_C(500000000);
            }
            produce_frames(3072);
        }
        physical_delay_ms=0;
        c.rate=16000;c.channels=MONO;
        int32_t io=150+(int32_t)cycle,patch=0;
        assert(!dev.open_input_stream(&dev,io,BUILTIN,&c,&v,0,"",1));
        dst.ext.mix.handle=io;
        assert(!dev.create_audio_patch(&dev,1,&src,1,&dst,&patch));
        produce();
        assert(v->read(v,b16,sizeof(b16))==sizeof(b16));
        for(unsigned i=24;i<160;i++)assert(b16[i]>=999 && b16[i]<=1000);
        assert(!dev.release_audio_patch(&dev,patch));
        dev.close_input_stream(&dev,v);
    }
    signal_mode=0;
    assert(!dev.release_audio_patch(&dev,stockh) && releases==1);
    assert(!dev.release_audio_patch(&dev,oh) && releases==2);
    dev.close_output_stream(&dev,output);assert(out_opens==1 && out_closes==1);
    dev.close_input_stream(&dev,original);assert(closes==1 && physical.api.read==stock_read);
    assert(!dev.common.close(&dev.common));
    puts("PASS HAL: original16 pointer/buffer/return/errno, untouched outputs/stock patches, one physical owner");
    puts("PASS virtual lifecycle: forced patches, late create/release, effect query live-only, no stock callbacks");
    puts("PASS pcm tap: lazy handle, aux exclusion, handle replacement/standby, error with positive HAL return");
    puts("PASS gating: paced missing-source silence, hardware muted/unknown, system mute, concurrent pcm error");
    puts("PASS root gate: successful PCM stays silent until fresh lease; concurrent revoke drops queued PCM");
    puts("PASS live cadence: 10ms empty reads preserve a pending 64ms/3072-frame physical read and its stride");
    puts("PASS implied mono16 capability: continuous FIR, DC gain, 1kHz pass / 12kHz reject, error clears tail");
    puts("PASS repeated mono16 opens after three >5s pauses with physical capture and same-generation lease renewal");
}
int main(void){
    decoder_checks();tap_checks();loader_checks();lease_checks();admission_checks();hal_checks();
    char identity_path[256];assert(snprintf(identity_path,sizeof(identity_path),"%s/%s",lease_directory,EFFECT_IDENTITY_FILE)>0);
    assert(!unlink(identity_path));
    remove_lease();assert(!rmdir(lease_directory));return 0;
}
