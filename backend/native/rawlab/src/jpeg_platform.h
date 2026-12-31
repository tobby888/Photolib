#ifndef PL_JPEG_PLATFORM_H
#define PL_JPEG_PLATFORM_H
#include <stddef.h>
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <io.h>
#include <process.h>
#else
#include <unistd.h>
#include <sys/mman.h>
#include <sys/uio.h>
#ifdef __APPLE__
#include <dispatch/dispatch.h>
#else
#include <pthread.h>
#endif
#endif

// Independent work areas can be returned immediately, including the
// coefficient bands that a progressive decoder has already consumed.
static inline void *pl_map(size_t bytes){
#ifdef _WIN32
    return VirtualAlloc(NULL,bytes,MEM_COMMIT|MEM_RESERVE,PAGE_READWRITE);
#else
    void *p=mmap(NULL,bytes,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANON,-1,0);
    return p==MAP_FAILED?NULL:p;
#endif
}
static inline void pl_unmap(void *p,size_t bytes){
#ifdef _WIN32
    (void)bytes;
    VirtualFree(p,0,MEM_RELEASE);
#else
    munmap(p,bytes);
#endif
}

typedef void (*PlTask)(void *,size_t);
#ifdef __APPLE__
static inline void pl_apply(int n,size_t pixels,void *context,PlTask task){
    (void)pixels;
    dispatch_apply_f(n,dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0),context,task);
}
#else
// Keep JPEG restart boundaries and job ordering identical on every host.
// Small probes run inline. Each larger batch borrows the calling thread,
// with at most three helpers and no threads left alive on return.
struct pl_jobs {
    void *context;
    PlTask run;
    int first,step,count;
};
#ifdef _WIN32
static unsigned __stdcall pl_run_jobs(void *context){
#else
static void *pl_run_jobs(void *context){
#endif
    struct pl_jobs *j=context;
    for(int i=j->first;i<j->count;i+=j->step)j->run(j->context,i);
    return 0;
}
static inline void pl_apply(int n,size_t pixels,void *context,PlTask task){
    enum { LIMIT=4 };
    int workers=pixels<256*1024?1:n<LIMIT?n:LIMIT;
    struct pl_jobs jobs[LIMIT];
#ifdef _WIN32
    HANDLE threads[LIMIT];
#else
    pthread_t threads[LIMIT];
#endif
    for(int i=0;i<workers;i++){
        jobs[i]=(struct pl_jobs){context,task,i,workers,n};
        if(i==0)continue;
#ifdef _WIN32
        threads[i]=(HANDLE)_beginthreadex(NULL,0,pl_run_jobs,jobs+i,0,NULL);
        if(!threads[i])
#else
        if(pthread_create(threads+i,NULL,pl_run_jobs,jobs+i))
#endif
        {
            // Finish the unscheduled partitions on this thread if a
            // process limit is reached, then join the active workers.
            for(int j=i;j<workers;j++)
                for(int k=j;k<n;k+=workers)task(context,k);
            workers=i;
            break;
        }
    }
    if(workers)pl_run_jobs(jobs);
    for(int i=1;i<workers;i++){
#ifdef _WIN32
        WaitForSingleObject(threads[i],INFINITE);
        CloseHandle(threads[i]);
#else
        pthread_join(threads[i],NULL);
#endif
    }
}
#endif
#endif
