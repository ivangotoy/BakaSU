#ifndef __KSU_H_APP_PROFILE
#define __KSU_H_APP_PROFILE

#include "uapi/app_profile.h"
#include "linux/init.h"

#ifdef CONFIG_64BIT
#define TIF_KSU_DISABLE_ESCAPE_WITH_ROOT 63
#else
#define TIF_KSU_DISABLE_ESCAPE_WITH_ROOT 31
#endif

// Escalate current process to root with the appropriate profile
int escape_with_root_profile(void);
// exec_ksud_by_path: also give what the exec of KSUD_PATH that follows needs, whatever the profile says
int __escape_with_root_profile(bool exec_ksud_by_path);

void disable_seccomp(void);
void escape_to_root_for_init(void);

void __init ksu_app_profile_init(void);

#endif
