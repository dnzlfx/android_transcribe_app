// Minimal C surface over llama.h for `libllmclean.so`.
//
// Every llama.h struct that is passed or returned by value stays on this side
// of the FFI boundary; the Rust side only sees opaque pointers, ints and char*.
// That way a llama.cpp upgrade shows up as a compile error here instead of as
// silently wrong struct offsets in hand-written Rust bindings.

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "llama.h"

struct lc_session {
    struct llama_model   * model;
    struct llama_context * ctx;
    const struct llama_vocab * vocab;
    struct llama_sampler * smpl;
    uint32_t n_ctx;
};

void lc_backend_init(void) {
    llama_backend_init();
}

void * lc_open(const char * path, int32_t n_ctx, int32_t n_batch, int32_t n_threads) {
    struct llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;                      // CPU only
    mp.load_mode    = LLAMA_LOAD_MODE_MMAP;   // use_mmap = true

    struct llama_model * model = llama_model_load_from_file(path, mp);
    if (!model) {
        return NULL;
    }

    struct llama_context_params cp = llama_context_default_params();
    cp.n_ctx           = (uint32_t) n_ctx;
    cp.n_batch         = (uint32_t) n_batch;
    cp.n_threads       = n_threads;
    cp.n_threads_batch = n_threads;
    cp.offload_kqv     = false;

    struct llama_context * ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        return NULL;
    }

    struct lc_session * h = calloc(1, sizeof(struct lc_session));
    if (!h) {
        llama_free(ctx);
        llama_model_free(model);
        return NULL;
    }
    h->model = model;
    h->ctx   = ctx;
    h->vocab = llama_model_get_vocab(model);
    h->n_ctx = llama_n_ctx(ctx);
    h->smpl  = llama_sampler_init_greedy();   // temperature 0.0, top_k 1
    if (!h->vocab || !h->smpl) {
        if (h->smpl) llama_sampler_free(h->smpl);
        llama_free(ctx);
        llama_model_free(model);
        free(h);
        return NULL;
    }
    return h;
}

void lc_close(void * p) {
    struct lc_session * h = p;
    if (!h) {
        return;
    }
    if (h->smpl) {
        llama_sampler_free(h->smpl);
    }
    llama_free(h->ctx);
    llama_model_free(h->model);
    free(h);
}

// Formats `system` + `user` with the model's own chat template, falling back to
// ChatML (what llama.cpp uses when the template is NULL). Returns the number of
// bytes the formatted prompt needs, or -1. `buf` may be NULL to measure first.
int32_t lc_format_prompt(void * p, const char * system_prompt, const char * user_text,
                         char * buf, int32_t cap) {
    struct lc_session * h = p;
    const char * tmpl = llama_model_chat_template(h->model, NULL);
    const struct llama_chat_message msgs[2] = {
        { "system", system_prompt },
        { "user",   user_text },
    };
    // strncpy() with the caller's cap-1 keeps the result NUL-terminated.
    return llama_chat_apply_template(tmpl, msgs, 2, true, buf, cap > 0 ? cap - 1 : 0);
}

// Number of tokens of an already formatted prompt (no BOS added), or -1.
int32_t lc_count_tokens(void * p, const char * text, int32_t len) {
    struct lc_session * h = p;
    int32_t n = llama_tokenize(h->vocab, text, len, NULL, 0, false, true);
    return n < 0 ? -n : n;
}

// Decodes the prompt and generates greedily. Returns the number of bytes
// written to `out`, or -1 on any failure (context full, decode error, ...).
int32_t lc_run(void * p, const char * prompt, int32_t n_predict, char * out, int32_t cap) {
    struct lc_session * h = p;
    const int32_t len = (int32_t) strlen(prompt);

    llama_token * toks = malloc(sizeof(llama_token) * ((size_t) h->n_ctx + 8));
    if (!toks) {
        return -1;
    }
    int32_t n = llama_tokenize(h->vocab, prompt, len, toks, (int32_t) h->n_ctx + 8, false, true);
    if (n <= 0 || llama_decode(h->ctx, llama_batch_get_one(toks, n)) != 0) {
        free(toks);
        return -1;
    }
    free(toks);

    int32_t used = 0;
    for (int32_t i = 0; i < n_predict && used < cap - 1; i++) {
        llama_token id = llama_sampler_sample(h->smpl, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, id)) {
            break;
        }
        char piece[256];
        const int32_t np = llama_token_to_piece(h->vocab, id, piece, (int32_t) sizeof(piece), 0, false);
        if (np <= 0) {
            break;
        }
        if (used + np > cap - 1) {
            break;
        }
        memcpy(out + used, piece, (size_t) np);
        used += np;
        if (llama_decode(h->ctx, llama_batch_get_one(&id, 1)) != 0) {
            break;
        }
    }
    out[used] = '\0';
    return used;
}
