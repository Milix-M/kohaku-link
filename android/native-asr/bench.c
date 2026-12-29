// Standalone device benchmark. Only pass synthetic public test clips.
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <time.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>
extern int32_t kohaku_recognize(const uint8_t*,size_t,const int16_t*,size_t,uint8_t*,size_t);
static double now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC,&ts);
    return ts.tv_sec * 1000.0 + ts.tv_nsec * 1e-6;
}
int main(int argc,char **argv) {
    if(argc<3) return 1;
    int fd=open(argv[1],O_RDONLY);
    struct stat s;
    if(fd<0 || fstat(fd,&s)) return 2;
    void *model=mmap(NULL,s.st_size,PROT_READ,MAP_PRIVATE,fd,0);
    close(fd);
    if(model==MAP_FAILED) return 3;
    static int16_t pcm[128000];
    for(int i=2;i<argc;i++){
        FILE *f=fopen(argv[i],"rb");
        if(!f) return 4;
        size_t n=fread(pcm,2,128000,f);
        fclose(f);
        uint8_t text[4097];
        double start=now();
        int bytes=kohaku_recognize(model,s.st_size,pcm,n,text,sizeof(text)-1);
        if(bytes<0) return 5;
        text[bytes]=0;
        printf("%s\t%.2f\t%s\n",argv[i],now()-start,text);
        fflush(stdout);
    }
    return 0;
}
