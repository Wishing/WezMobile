#ifndef WEZMOBILE_IOS_H
#define WEZMOBILE_IOS_H

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Returns a heap-allocated UTF-8 string describing the linked Rust core
 * version, upstream WezTerm revision, and initial runtime zoom percentage.
 * Caller must release the returned pointer with `wezmobile_ios_free_string`.
 */
char *wezmobile_ios_version(void);

/**
 * Frees a string previously returned by `wezmobile_ios_version`.
 * Passing NULL is a safe no-op.
 */
void wezmobile_ios_free_string(char *ptr);

#ifdef __cplusplus
}
#endif

#endif /* WEZMOBILE_IOS_H */
