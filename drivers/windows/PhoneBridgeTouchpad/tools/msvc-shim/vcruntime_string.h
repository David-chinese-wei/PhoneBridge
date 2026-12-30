#pragma once
#include <vcruntime.h>
void* __cdecl memcpy(void*, const void*, size_t);
void* __cdecl memmove(void*, const void*, size_t);
void* __cdecl memset(void*, int, size_t);
int __cdecl memcmp(const void*, const void*, size_t);
wchar_t* __cdecl wcschr(const wchar_t*, wchar_t);
wchar_t* __cdecl wcsrchr(const wchar_t*, wchar_t);
