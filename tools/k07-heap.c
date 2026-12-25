// Diagnostic object linked only into the Linux/glibc soak binary.
#include <malloc.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

static void *observe(void *unused) {
    (void)unused;
    for (;;) {
        if (unlink("trim.request") == 0) {
            int released = malloc_trim(0);
            FILE *done = fopen("trim.done", "w");
            if (done) { fprintf(done, "%d\n", released); fclose(done); }
        }
        struct mallinfo2 m = mallinfo2();
        FILE *out = fopen("heap.tmp", "w");
        if (out) {
            fprintf(out, "%zu %zu %zu\n", m.uordblks, m.hblkhd, m.fordblks);
            fclose(out);
            rename("heap.tmp", "heap");
        }
        sleep(2);
    }
    return NULL;
}

__attribute__((constructor)) static void probe(void) {
    if (!getenv("K07_OBSERVE")) return;
    pthread_t thread;
    if (pthread_create(&thread, NULL, observe, NULL) != 0) abort();
    pthread_detach(thread);
}
