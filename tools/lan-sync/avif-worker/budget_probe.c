/* Test executable only; never copied to application resources. */
#include "sandbox.h"
#include <stdio.h>
int main(void) {
    MEMORYSTATUSEX memory={0}; memory.dwLength=sizeof(memory);
    if(!GlobalMemoryStatusEx(&memory) || memory.ullAvailPageFile<256ULL*1024*1024) return 40;
    const uint64_t requested=64ULL*1024*1024+24;
    if(!ccb_sandbox(requested)) return 40;
    SYSTEM_INFO system={0}; GetSystemInfo(&system);
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION observed={0};
    if(!QueryInformationJobObject(ccb_job,JobObjectExtendedLimitInformation,&observed,sizeof(observed),NULL) ||
       !system.dwPageSize || !observed.ProcessMemoryLimit || observed.ProcessMemoryLimit>requested ||
       requested-observed.ProcessMemoryLimit>=system.dwPageSize || observed.ProcessMemoryLimit%system.dwPageSize) return 3;
    fprintf(stderr,"CCB_AVIF_JOB_MEMORY requested=%llu applied=%llu page=%lu\n",
        (unsigned long long)requested,(unsigned long long)observed.ProcessMemoryLimit,(unsigned long)system.dwPageSize);
    void *allocation=VirtualAlloc(NULL,128ULL*1024*1024,MEM_COMMIT|MEM_RESERVE,PAGE_READWRITE);
    if(allocation) { VirtualFree(allocation,0,MEM_RELEASE); return 1; }
    DWORD error=GetLastError();
    if(error!=ERROR_NOT_ENOUGH_MEMORY && error!=ERROR_COMMITMENT_LIMIT) return 2;
    puts("CCB_AVIF_JOB_MEMORY_REFUSAL"); return 0;
}
