#pragma once
#include <vcruntime.h>
#ifdef __cplusplus
extern "C" {
#endif
typedef enum _EXCEPTION_DISPOSITION {
    ExceptionContinueExecution = 0,
    ExceptionContinueSearch = 1,
    ExceptionNestedException = 2,
    ExceptionCollidedUnwind = 3
} EXCEPTION_DISPOSITION;
struct _EXCEPTION_POINTERS;
struct _CONTEXT;
typedef int (__cdecl *_PHNDLR)(int);
unsigned long __cdecl GetExceptionCode(void);
void* __cdecl GetExceptionInformation(void);
#ifdef __cplusplus
}
#endif
#define EXCEPTION_EXECUTE_HANDLER 1
#define EXCEPTION_CONTINUE_SEARCH 0
#define EXCEPTION_CONTINUE_EXECUTION -1
#define __try if (1)
#define __except(x) else if (0)
#define __finally if (0)
