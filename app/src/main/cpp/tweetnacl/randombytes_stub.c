#include <stdint.h>
/* TweetNaCl's keypair functions reference randombytes; KAI only uses Ed25519 verify,
   so provide a deterministic stub instead of pulling an RNG into the guard. */
void randombytes(unsigned char *x, unsigned long long n) {
    for (unsigned long long i = 0; i < n; i++) x[i] = (unsigned char)(i * 31u + 7u);
}
