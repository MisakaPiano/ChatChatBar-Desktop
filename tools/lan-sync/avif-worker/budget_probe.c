/* Test executable only; never copied to application resources. */
#include "sandbox.h"
#include <stdio.h>
int main(void) {
    MEMORYSTATUSEX memory={0}; memory.dwLength=sizeof(memory);
    if(!GlobalMemoryStatusEx(&memory) || memory.ullAvailPageFile<256ULL*1024*1024) return 40;
    if(!ccb_sandbox(64ULL*1024*1024)) return 40;
    void *allocation=VirtualAlloc(NULL,128ULL*1024*1024,MEM_COMMIT|MEM_RESERVE,PAGE_READWRITE);
    if(allocation) { VirtualFree(allocation,0,MEM_RELEASE); return 1; }
    DWORD error=GetLastError();
    if(error!=ERROR_NOT_ENOUGH_MEMORY && error!=ERROR_COMMITMENT_LIMIT) return 2;
    puts("CCB_AVIF_JOB_MEMORY_REFUSAL"); return 0;
}
