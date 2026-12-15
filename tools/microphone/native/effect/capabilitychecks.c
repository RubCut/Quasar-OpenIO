#define _GNU_SOURCE
#include "capability_abi.h"
#include "effect_abi.h"
#include "identity.h"
#include "host_policy.h"
#include "mock_api.h"
#include "stock_identity.h"
#include <assert.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <link.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static char stock_image[64];
static int find_stock(struct dl_phdr_info *info, size_t size, void *opaque) {
    (void)size;(void)opaque;
    if (!strncmp(info->dlpi_name,"/proc/self/fd/",14)) {
        assert(!stock_image[0] && strlen(info->dlpi_name)<sizeof(stock_image));
        strcpy(stock_image,info->dlpi_name);
    }
    return 0;
}
static void copy_stock(const char *source) {
    FILE *in=fopen(source,"rb"),*out=fopen(STOCK_PATH,"wb");assert(in && out);
    unsigned char bytes[4096];size_t n;
    while ((n=fread(bytes,1,sizeof(bytes),in))) assert(fwrite(bytes,1,n,out)==n);
    assert(!ferror(in) && fclose(in)==0 && fclose(out)==0);
}
int main(int argc, char **argv) {
    assert(argc==4);
    const char *scenario=argv[2];
    assert(access(STOCK_PATH,F_OK)==-1 && errno==ENOENT);
    void *effect=dlopen(argv[1],RTLD_NOW|RTLD_LOCAL);assert(effect);
    audio_effect_library_t *aeli=dlsym(effect,"AELI");
    openio_mic_effect_can_isolate_v1_fn capability=
        (openio_mic_effect_can_isolate_v1_fn)dlsym(effect,"openio_mic_effect_can_isolate_v1");
    assert(aeli && capability && aeli->tag==AUDIO_EFFECT_LIBRARY_TAG && aeli->version==EFFECT_LIBRARY_API_VERSION);
    Dl_info a,b;assert(dladdr(aeli,&a) && dladdr((void *)capability,&b));
    assert(a.dli_fbase==b.dli_fbase && !strcmp(b.dli_fname,argv[1]));
    assert(!dlsym(effect,"is_verified_virtual") && !dlsym(effect,"stock_library"));
    const int32_t unknown[]={INT32_MIN,-1,0,16,7001,7002,INT32_MAX};
    for (unsigned i=0;i<sizeof(unknown)/sizeof(unknown[0]);i++) assert(capability(unknown[i])==0);
    assert(!dlopen(PRIMARY_PATH,RTLD_NOW|RTLD_LOCAL|RTLD_NOLOAD));
    if (strcmp(scenario,"notloaded")) {
        void *primary=dlopen(PRIMARY_PATH,RTLD_NOW|RTLD_LOCAL);assert(primary);
        assert(!dlsym(RTLD_DEFAULT,"openio_mic_is_virtual_input"));
        void (*set_io)(int32_t)=(void (*)(int32_t))dlsym(primary,"mock_set_io");
        void (*set_answer)(int)=(void (*)(int))dlsym(primary,"mock_set_answer");assert(set_io && set_answer);
        if (!strcmp(scenario,"normal")) {
            assert(capability(7001)==1 && capability(7002)==0 && capability(16)==0);
            assert(capability(0)==0 && capability(-1)==0 && capability(INT32_MAX)==0);
            const int answers[]={-1,0,2,INT_MAX};
            for (unsigned i=0;i<sizeof(answers)/sizeof(answers[0]);i++) {
                set_answer(answers[i]);assert(capability(7001)==0);
            }
            set_answer(1);set_io(-1);assert(capability(7001)==0);
            set_io(7002);assert(capability(7001)==0 && capability(7002)==1);
            set_io(7001);assert(capability(7001)==1);
            assert(dlclose(primary)==0); /* Effect's retained gate ref keeps it callable. */
            assert(capability(7001)==1);set_io(-1);assert(capability(7001)==0);
            set_io(7001);
        } else {
            assert(!strcmp(scenario,"unavailable"));
            assert(capability(7001)==0 && capability(7002)==0 && capability(16)==0);
            set_io(7002);assert(capability(7002)==0);set_io(7001);
        }
    }
    assert(access(STOCK_PATH,F_OK)==-1 && errno==ENOENT);
    dl_iterate_phdr(find_stock,NULL);assert(!stock_image[0]);
    /* Restoring the original must still allow the FIRST stock initialization.
     * An accidental capability call to stock_library() would have poisoned once. */
    copy_stock(argv[3]);
    effect_descriptor_t descriptor;
    assert(aeli->get_descriptor(&vqe_uuid,&descriptor)==0);
    dl_iterate_phdr(find_stock,NULL);assert(stock_image[0]);
    void *stock=dlopen(stock_image,RTLD_NOW|RTLD_LOCAL|RTLD_NOLOAD);assert(stock);
    mock_stats_fn stats=(mock_stats_fn)dlsym(stock,"mock_get_stats");assert(stats);
    assert(!stats()->creates && !stats()->releases && stats()->descriptors==1 &&
           !stats()->processes && !stats()->commands);
    struct mock_stats before=*stats();
    int expected=!strcmp(scenario,"normal");
    assert(capability(7001)==expected && capability(7002)==0);
    assert(!memcmp(&before,stats(),sizeof(before)));
    puts("PASS capability ABI1 same image as AELI; missing stock does not initialize/poison backend; zero capability AELI callbacks");
    if (expected) puts("PASS capability retries absent primary, exact current/unknown/closed I/O, non-1 rejection and retained RTLD_LOCAL gate");
    else puts("PASS capability unavailable/unverified gate returns 0, never loads an absent primary");
    return 0;
}
