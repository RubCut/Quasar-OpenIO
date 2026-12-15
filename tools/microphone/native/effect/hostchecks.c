#define _GNU_SOURCE
#include "effect_abi.h"
#include "mock_api.h"
#include "identity.h"
#include "host_policy.h"
#include "stock_identity.h"
#include <assert.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

static audio_effect_library_t *proxy;
static mock_stats_fn stats;
static mock_results_fn results;
static void (*set_io)(int32_t);
static void (*set_answer)(int);
static effect_config_t config(unsigned mode) {
    effect_config_t c={0};
    c.inputCfg.samplingRate=c.outputCfg.samplingRate=48000;
    c.inputCfg.channels=c.outputCfg.channels=INPUT_MONO;
    c.inputCfg.format=c.outputCfg.format=PCM16;
    c.inputCfg.mask=c.outputCfg.mask=EFFECT_CONFIG_ALL;
    c.inputCfg.accessMode=EFFECT_BUFFER_ACCESS_READ;c.outputCfg.accessMode=mode;
    return c;
}
static int status_command(effect_handle_t h, unsigned cmd, unsigned size, void *data) {
    int32_t status=12345;uint32_t reply_size=32;
    assert((*h)->command(h,cmd,size,data,&reply_size,&status)==0);
    assert(reply_size==sizeof(status));return status;
}
static int set_config(effect_handle_t h, effect_config_t *c) {
    return status_command(h,EFFECT_CMD_SET_CONFIG,sizeof(*c),c);
}
static effect_config_t get_config(effect_handle_t h) {
    effect_config_t c;uint32_t n=sizeof(c);
    assert((*h)->command(h,EFFECT_CMD_GET_CONFIG,0,NULL,&n,&c)==0 && n==sizeof(c));return c;
}
static effect_handle_t make(int32_t io) {
    effect_handle_t h=NULL;assert(proxy->create_effect(&vqe_uuid,42,io,&h)==0 && h);return h;
}
static void release_handle(effect_handle_t h) { assert(proxy->release_effect(h)==0); }
static void forwarding(void) {
    effect_uuid_t other=vqe_uuid;other.timeLow++;
    effect_handle_t h=NULL;
    unsigned creates=stats()->creates;
    assert(proxy->create_effect(&other,81,7001,&h)==0);
    assert(stats()->creates==creates+1 && h==stats()->handle);
    assert(stats()->uuid_pointer==&other && stats()->out_pointer==&h && stats()->session==81 && stats()->io==7001);
    int payload=99;
    assert((*h)->command(h,0x10002,sizeof(payload),&payload,NULL,NULL)==74);
    assert(stats()->command==0x10002 && stats()->command_data==&payload);
    assert((*h)->process(h,NULL,NULL)==73);
    effect_descriptor_t d;
    assert((*h)->get_descriptor(h,&d)==75 && (unsigned char)d.name[0]==0x5a);
    results(0,-EIO,0);
    assert(proxy->release_effect(h)==-EIO && stats()->handle==h);
    results(0,0,0);release_handle(h);
    unsigned releases=stats()->releases;
    assert(proxy->release_effect(h)==-EINVAL && proxy->release_effect(NULL)==-EINVAL);
    assert(stats()->releases==releases);
    results(-EAGAIN,0,0);
    h=NULL;assert(proxy->create_effect(&vqe_uuid,64,1234,&h)==-EAGAIN && !h);
    assert(stats()->session==64 && stats()->io==1234);
    results(0,0,-ENOTSUP);
    assert(proxy->get_descriptor(&other,&d)==-ENOTSUP);
    assert(stats()->uuid_pointer==&other && stats()->descriptor_pointer==&d);
    results(0,0,0);
    assert(proxy->get_descriptor(&vqe_uuid,&d)==0 && (unsigned char)d.name[0]==0x6b);
    assert(proxy->create_effect(NULL,0,7001,&h)==-EINVAL);
    assert(proxy->create_effect(&other,0,7001,NULL)==-EINVAL);
    puts("PASS exact stock pointers/arguments/statuses, direct interface forwarding, ownership and failed-release retry");
}
static void fallback(void) {
    unsigned n=stats()->creates;
    effect_handle_t a=make(7001),b=make(16),c=make(-1);
    assert(stats()->creates==n+3);
    assert((*a)->process(a,NULL,NULL)==73);
    release_handle(b);release_handle(a);release_handle(c);
    puts("PASS unavailable/unverified gate delegates even the prospective virtual I/O and stock16");
}
static void invalid_configs(effect_handle_t h) {
    effect_config_t good=config(EFFECT_BUFFER_ACCESS_WRITE),bad;
    assert(status_command(h,EFFECT_CMD_INIT,0,NULL)==0);
    assert(status_command(h,EFFECT_CMD_ENABLE,0,NULL)==-EINVAL);
    for (unsigned i=0;i<12;i++) {
        bad=good;
        switch (i) {
        case 0:bad.inputCfg.channels=bad.outputCfg.channels=0xffff;break;
        case 1:bad.inputCfg.format=bad.outputCfg.format=5;break;
        case 2:bad.inputCfg.samplingRate=bad.outputCfg.samplingRate=44100;break;
        case 3:bad.inputCfg.samplingRate=16000;break;
        case 4:bad.outputCfg.channels=INDEX_MONO;break;
        case 5:bad.outputCfg.accessMode=EFFECT_BUFFER_ACCESS_READ;break;
        case 6:bad.inputCfg.accessMode=EFFECT_BUFFER_ACCESS_WRITE;break;
        case 7:bad.inputCfg.bufferProvider.cookie=&good;break;
        case 8:bad.inputCfg.mask=0;break;
        case 9:bad.outputCfg.mask|=0x8000;break;
        case 10:bad.inputCfg.channels=bad.outputCfg.channels=1;break;
        case 11:bad.inputCfg.buffer.frameCount=2;bad.outputCfg.buffer.frameCount=4;break;
        }
        assert(set_config(h,&bad)==-EINVAL);
        assert(status_command(h,EFFECT_CMD_ENABLE,0,NULL)==-EINVAL);
    }
    assert(set_config(h,&good)==0);
    effect_config_t before=get_config(h);
    bad=good;bad.inputCfg.format=5;
    assert(set_config(h,&bad)==-EINVAL);
    effect_config_t after=get_config(h);assert(!memcmp(&before,&after,sizeof(before)));
    uint32_t n=3;int status=888;
    assert((*h)->command(h,EFFECT_CMD_ENABLE,0,NULL,&n,&status)==-EINVAL && status==888);
    n=sizeof(status);assert((*h)->command(h,EFFECT_CMD_SET_CONFIG,1,&good,&n,&status)==-EINVAL);
    assert((*h)->command(h,EFFECT_CMD_SET_VOLUME,4,&status,NULL,NULL)==-EINVAL);
    assert((*h)->command(h,0x10000,0,NULL,NULL,NULL)==-EINVAL);
    puts("PASS unsupported mono configs fail without stock create, malformed commands and unsupported controls rejected");
}
static void mono(void) {
    effect_handle_t stock_owner=make(16);
    unsigned creates=stats()->creates,releases=stats()->releases;
    effect_handle_t h=make(7001),second=make(7001);
    assert(h!=second && stats()->creates==creates);
    invalid_configs(h);
    effect_config_t c=config(EFFECT_BUFFER_ACCESS_WRITE);
    assert(set_config(h,&c)==0 && status_command(h,EFFECT_CMD_ENABLE,0,NULL)==0);
    assert(status_command(h,EFFECT_CMD_ENABLE,0,NULL)==-ENOSYS);
    long page=sysconf(_SC_PAGESIZE);assert(page>0);
    int16_t *input=mmap(NULL,(size_t)page,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
    assert(input!=MAP_FAILED);
    size_t frames=(size_t)page/2;
    int16_t *expected=malloc((size_t)page),*output=malloc((size_t)page);assert(expected && output);
    for (size_t i=0;i<frames;i++) input[i]=(int16_t)((i*3571u)&65535u);
    memcpy(expected,input,(size_t)page);memset(output,0,(size_t)page);
    assert(mprotect(input,(size_t)page,PROT_READ)==0);
    audio_buffer_t in={.frameCount=frames,.s16=input},out={.frameCount=frames,.s16=output};
    assert((*h)->process(h,&in,&out)==0);
    assert(!memcmp(output,expected,(size_t)page) && !memcmp(input,expected,(size_t)page));
    assert(in.frameCount==frames && out.frameCount==frames);
    assert((*h)->process(h,&in,&in)==0);
    audio_buffer_t wrong=out;wrong.frameCount--;
    assert((*h)->process(h,&in,&wrong)==-EINVAL);
    assert((*h)->process(h,NULL,&out)==-EINVAL);
    wrong=out;wrong.frameCount=SIZE_MAX;
    assert((*h)->process(h,&wrong,&wrong)==-EINVAL);
    int16_t overlapping[6]={1,2,3,4,5,6};
    audio_buffer_t p={.frameCount=3,.s16=overlapping},q={.frameCount=3,.s16=overlapping+1};
    assert((*h)->process(h,&p,&q)==-EINVAL && overlapping[1]==2);
    c.inputCfg.buffer=in;c.outputCfg.buffer=out;
    assert(set_config(h,&c)==0 && (*h)->process(h,NULL,NULL)==0);
    assert((*h)->command(h,EFFECT_CMD_RESET,0,NULL,NULL,NULL)==0);
    assert((*h)->process(h,NULL,NULL)==0 && !memcmp(input,expected,(size_t)page));
    assert(status_command(h,EFFECT_CMD_DISABLE,0,NULL)==0);
    memset(output,0,(size_t)page);
    assert((*h)->process(h,&in,&out)==-ENODATA && !memcmp(output,expected,(size_t)page));
    assert(status_command(h,EFFECT_CMD_DISABLE,0,NULL)==-ENOSYS);
    assert(status_command(h,EFFECT_CMD_ENABLE,0,NULL)==0);
    effect_descriptor_t d;
    assert((*h)->get_descriptor(h,&d)==0 && !memcmp(&d,stock_descriptor_bytes,sizeof(d)));
    assert(!(*h)->process_reverse);
    uint32_t device=0x80000004,n=8;
    assert((*h)->command(h,EFFECT_CMD_SET_INPUT_DEVICE,4,&device,&n,NULL)==0 && n==0);
    assert((*h)->command(h,EFFECT_CMD_SET_AUDIO_SOURCE,4,&device,NULL,NULL)==0);
    assert(stats()->creates==creates && stats()->releases==releases);
    release_handle(h);
    assert(stats()->releases==releases);
    assert(status_command(second,EFFECT_CMD_ENABLE,0,NULL)==-EINVAL);
    c=config(EFFECT_BUFFER_ACCESS_ACCUMULATE);
    c.inputCfg.samplingRate=c.outputCfg.samplingRate=16000;
    c.inputCfg.channels=c.outputCfg.channels=INDEX_MONO;
    assert(set_config(second,&c)==0 && status_command(second,EFFECT_CMD_ENABLE,0,NULL)==0);
    int16_t x[]={32767,-32768,20,-20,5},y[]={20,-20,5,-5,-2};
    const int16_t sum[]={32767,-32768,25,-25,3},copy[]={32767,-32768,20,-20,5};
    in=(audio_buffer_t){.frameCount=5,.s16=x};out=(audio_buffer_t){.frameCount=5,.s16=y};
    assert((*second)->process(second,&in,&out)==0 && !memcmp(y,sum,sizeof(y)) && !memcmp(x,copy,sizeof(x)));
    assert((*second)->process(second,&in,&in)==-EINVAL && !memcmp(x,copy,sizeof(x)));
    release_handle(second);assert(stats()->releases==releases);
    assert((*stock_owner)->process(stock_owner,NULL,NULL)==73);
    release_handle(stock_owner);assert(stats()->releases==releases+1);
    free(expected);free(output);assert(munmap(input,(size_t)page)==0);
    puts("PASS isolated mono handles, read-only input, exact WRITE/in-place, saturating ACCUMULATE, RESET, disabled drain and release");
}
static void identity_checks(void) {
    char digest[65];identity_sha256((const uint8_t *)"abc",3,digest);
    assert(!strcmp(digest,"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
    identity_sha256(NULL,0,digest);
    assert(!strcmp(digest,"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"));
    int fd=identity_open(STOCK_PATH,&stock_expected);assert(fd>=0);close(fd);
    struct identity wrong=stock_expected;wrong.build_id="00";
    assert(identity_open(STOCK_PATH,&wrong)<0);
    wrong=stock_expected;wrong.machine=40;assert(identity_open(STOCK_PATH,&wrong)<0);
    wrong=stock_expected;wrong.sha256="00";assert(identity_open(STOCK_PATH,&wrong)<0);
    fd=identity_sealed_copy(STOCK_PATH,&stock_expected,"host-seal-check");assert(fd>=0);
    int seals=F_SEAL_SEAL|F_SEAL_WRITE|F_SEAL_GROW|F_SEAL_SHRINK;
    assert(fcntl(fd,F_GET_SEALS)==seals && (fcntl(fd,F_GETFD)&FD_CLOEXEC));
    errno=0;assert(pwrite(fd,"X",1,0)==-1 && errno==EPERM);
    errno=0;assert(ftruncate(fd,1)==-1 && errno==EPERM);
    errno=0;assert(ftruncate(fd,(off_t)stock_expected.size+1)==-1 && errno==EPERM);
    close(fd);
    assert(identity_sealed_copy(STOCK_PATH,&wrong,"bad-hash")<0);
    puts("PASS immutable verified memfd snapshot: CLOEXEC, WRITE/GROW/SHRINK/SEAL enforced; bad hash rejected");
    puts("PASS SHA256 known vectors, actual ELF hash/BuildID/machine validation");
}
int main(int argc, char **argv) {
    assert(argc==3);const char *scenario=argv[2];
    void *ref=dlopen(argv[1],RTLD_NOW|RTLD_LOCAL);
    if (!ref) {fprintf(stderr,"proxy dlopen: %s\n",dlerror());return 1;}
    proxy=dlsym(ref,"AELI");assert(proxy && proxy->tag==AUDIO_EFFECT_LIBRARY_TAG && proxy->version==EFFECT_LIBRARY_API_VERSION);
    if (!strcmp(scenario,"initfail")) {
        effect_handle_t h=NULL;effect_descriptor_t d;
        assert(proxy->create_effect(&vqe_uuid,42,7001,&h)==-ENODEV && !h);
        assert(proxy->get_descriptor(&vqe_uuid,&d)==-ENODEV);
        assert(proxy->release_effect(NULL)==-ENODEV);
        puts("PASS missing/wrong original or invalid AELI causes sticky initialization failure, never fake-all");
        return 0;
    }
    effect_handle_t bootstrap=make(16);
    Dl_info owner;assert(dladdr((const void *)(*bootstrap)->process,&owner));
    void *stock=dlopen(owner.dli_fname,RTLD_NOW|RTLD_LOCAL|RTLD_NOLOAD);assert(stock);
    stats=(mock_stats_fn)dlsym(stock,"mock_get_stats");results=(mock_results_fn)dlsym(stock,"mock_set_results");
    assert(stats && results);
    release_handle(bootstrap);
    identity_checks();
    if (!strcmp(scenario,"notloaded")) {
        fallback();
        assert(!dlopen(PRIMARY_PATH,RTLD_NOW|RTLD_LOCAL|RTLD_NOLOAD));
        puts("PASS NOLOAD does not instantiate an unloaded primary HAL");return 0;
    }
    void *primary=dlopen(PRIMARY_PATH,RTLD_NOW|RTLD_LOCAL);assert(primary);
    assert(!dlsym(RTLD_DEFAULT,"openio_mic_is_virtual_input"));
    if (!strcmp(scenario,"fallback")) {fallback();return 0;}
    set_io=(void (*)(int32_t))dlsym(primary,"mock_set_io");
    set_answer=(void (*)(int))dlsym(primary,"mock_set_answer");assert(set_io && set_answer);
    forwarding();mono();
    unsigned n=stats()->creates;
    effect_handle_t h=make(7002);assert(stats()->creates==n+1);release_handle(h);
    set_answer(-1);h=make(7001);assert(stats()->creates==n+2);release_handle(h);
    set_answer(2);h=make(7001);assert(stats()->creates==n+3);release_handle(h);
    set_answer(1);set_io(-1);h=make(7001);assert(stats()->creates==n+4);release_handle(h);
    set_io(7001);h=make(7001);assert(stats()->creates==n+4);
    set_io(-1);release_handle(h);assert(stats()->creates==n+4);
    puts("PASS RTLD_LOCAL gate via exact NOLOAD handle; unknown/closed IDs and non-1 replies delegate, local ownership survives close");
    return 0; /* Production intentionally retains DSO references for process lifetime. */
}
