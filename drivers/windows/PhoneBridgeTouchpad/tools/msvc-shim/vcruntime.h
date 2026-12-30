#pragma once
#include <sal.h>
typedef __UINTPTR_TYPE__ uintptr_t;
typedef __INTPTR_TYPE__ intptr_t;
#ifndef _SIZE_T_DEFINED
#define _SIZE_T_DEFINED
typedef __SIZE_TYPE__ size_t;
#endif
#ifndef _WCHAR_T_DEFINED
#define _WCHAR_T_DEFINED
typedef __WCHAR_TYPE__ wchar_t;
#endif
#ifdef __cplusplus
#define _CRT_NOEXCEPT noexcept
#define _CRT_BEGIN_C_HEADER extern "C" {
#define _CRT_END_C_HEADER }
#else
#define _CRT_NOEXCEPT
#define _CRT_BEGIN_C_HEADER
#define _CRT_END_C_HEADER
#endif
#define __CRTDECL __cdecl
#define _CRTIMP
#define _CRT_ALIGN(x) __declspec(align(x))
#define _CRT_STRINGIZE(x) #x
#define _CRT_WIDE(x) L##x
#define _CRT_DEPRECATE_TEXT(t)
#define _CRT_INSECURE_DEPRECATE(x)
#define _CRT_NONSTDC_DEPRECATE(x)
#define _CRT_OBSOLETE(x)
