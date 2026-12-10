#ifndef CCB_AVIF_SANDBOX_H
#define CCB_AVIF_SANDBOX_H
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdint.h>

/* Set before opening image data. No child processes and no interactive crash UI.
 * The job handle remains open until this process exits; only this process owns it. */
static HANDLE ccb_job;
static int ccb_sandbox(uint64_t memory_bytes) {
    SYSTEM_INFO system = {0};
    GetSystemInfo(&system);
    if (!system.dwPageSize || memory_bytes < system.dwPageSize) return 0;
    /* Job limits are page-granular. Round DOWN: never enlarge the record budget. */
    const SIZE_T applied_memory = (SIZE_T)(memory_bytes - memory_bytes % system.dwPageSize);
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits = {0};
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX);
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_PROCESS_MEMORY |
        JOB_OBJECT_LIMIT_ACTIVE_PROCESS | JOB_OBJECT_LIMIT_PROCESS_TIME |
        JOB_OBJECT_LIMIT_DIE_ON_UNHANDLED_EXCEPTION;
    limits.BasicLimitInformation.ActiveProcessLimit = 1;
    limits.BasicLimitInformation.PerProcessUserTimeLimit.QuadPart = 10LL * 10000000LL;
    limits.ProcessMemoryLimit = applied_memory;
    ccb_job = CreateJobObjectW(NULL, NULL);
    if (!ccb_job) return 0;
    if (!SetInformationJobObject(ccb_job, JobObjectExtendedLimitInformation, &limits, sizeof(limits)) ||
        !AssignProcessToJobObject(ccb_job, GetCurrentProcess())) {
        CloseHandle(ccb_job); ccb_job = NULL; return 0;
    }
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION observed = {0};
    return QueryInformationJobObject(ccb_job, JobObjectExtendedLimitInformation, &observed, sizeof(observed), NULL) &&
        observed.ProcessMemoryLimit == applied_memory &&
        observed.BasicLimitInformation.ActiveProcessLimit == 1 &&
        (observed.BasicLimitInformation.LimitFlags & limits.BasicLimitInformation.LimitFlags) == limits.BasicLimitInformation.LimitFlags;
}
#endif
