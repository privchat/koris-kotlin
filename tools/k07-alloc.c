// Linux x64 diagnostic only. The tracker uses static storage outside Rust's
// allocator. Never persist allocation addresses, contents or request data.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <execinfo.h>
#include <pthread.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdio.h>
#include <unistd.h>

enum { DEPTH = 24, SLOTS = 131072, BUCKETS = 65536 };
struct trace { uint64_t size, pc[DEPTH]; };
struct slot { void *key; unsigned next; struct trace trace; };
static struct slot pool[SLOTS];
static unsigned heads[BUCKETS], available, high, missing;
static _Atomic uint64_t small;
static pthread_mutex_t guard = PTHREAD_MUTEX_INITIALIZER;
static unsigned bucket(void *p, size_t n) {
    uint64_t h = ((uintptr_t)p >> 3) * UINT64_C(11400714819323198485);
    h ^= h >> 33;
    return n < 1024 && (h & 31) ? BUCKETS : h >> 48;
}
void k07_add(void *p, size_t n) {
    if (!p) return;
    if (n < 1024) atomic_fetch_add_explicit(&small, n, memory_order_relaxed);
    unsigned b = bucket(p, n);
    if (b == BUCKETS) return;
    void *pc[DEPTH];
    int frames = backtrace(pc, DEPTH);
    pthread_mutex_lock(&guard);
    unsigned i = available;
    if (i) available = pool[i].next;
    else if (high + 1 < SLOTS) i = ++high;
    else { missing++; pthread_mutex_unlock(&guard); return; }
    struct slot *s = pool + i;
    s->key = p;
    s->trace.size = n;
    for (int j = 0; j < DEPTH; j++)
        s->trace.pc[j] = j < frames ? (uintptr_t)pc[j] : 0;
    s->next = heads[b];
    heads[b] = i;
    pthread_mutex_unlock(&guard);
}
void k07_remove(void *p, size_t n) {
    if (n < 1024) atomic_fetch_sub_explicit(&small, n, memory_order_relaxed);
    unsigned b = bucket(p, n);
    if (b == BUCKETS) return;
    pthread_mutex_lock(&guard);
    unsigned *link = heads + b;
    while (*link && pool[*link].key != p) link = &pool[*link].next;
    unsigned i = *link;
    if (i) {
        struct slot *s = pool + i;
        *link = s->next;
        s->key = NULL;
        s->next = available;
        available = i;
    } else missing++;
    pthread_mutex_unlock(&guard);
}
static void *capture(void *unused) {
    Dl_info info;
    if (!dladdr((void *)k07_add, &info)) return NULL;
    uintptr_t base = (uintptr_t)info.dli_fbase;
    for (;;) {
        usleep(100000);
        if (unlink("stack.request")) continue;
        FILE *out = fopen("stack.tmp", "wb");
        if (!out) continue;
        pthread_mutex_lock(&guard);
        uint64_t meta[] = {small, missing};
        fwrite(meta, sizeof(meta), 1, out);
        for (unsigned i = 1; i <= high; i++) {
            if (!pool[i].key) continue;
            struct trace t = pool[i].trace;
            for (int j = 0; j < DEPTH; j++) {
                uintptr_t pc = t.pc[j];
                t.pc[j] = pc > base && pc - base < (1ULL << 30) ? pc - base - 1 : 0;
            }
            fwrite(&t, sizeof(t), 1, out);
        }
        pthread_mutex_unlock(&guard);
        int failed = ferror(out);
        if (!fclose(out) && !failed) rename("stack.tmp", "stack.bin");
    }
    return NULL;
}
__attribute__((constructor)) static void start_capture(void) {
    pthread_t thread;
    if (!pthread_create(&thread, NULL, capture, NULL)) pthread_detach(thread);
}
