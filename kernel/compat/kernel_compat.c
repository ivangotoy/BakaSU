#include <linux/version.h>
#include <linux/fs.h>
#if LINUX_VERSION_CODE >= KERNEL_VERSION(4, 11, 0)
#include <linux/sched/task.h>
#include <linux/sched/signal.h>
#else
#include <linux/sched.h>
#endif
#include <linux/uaccess.h>
#include <linux/mm.h>
#include <linux/slab.h>
#include <linux/vmalloc.h>
#include <linux/errno.h>

#include "klog.h" // IWYU pragma: keep
#include "kernel_compat.h"
#include "ksu.h"

ssize_t ksu_kernel_read_compat(struct file *p, void *buf, size_t count, loff_t *pos)
{
#if LINUX_VERSION_CODE >= KERNEL_VERSION(4, 14, 0) || defined(KSU_OPTIONAL_KERNEL_READ)
    return kernel_read(p, buf, count, pos);
#else // https://elixir.bootlin.com/linux/v4.14.336/source/fs/read_write.c#L418
    mm_segment_t old_fs;
    old_fs = get_fs();
    set_fs(get_ds());
    ssize_t result = vfs_read(p, (void __user *)buf, count, pos);
    set_fs(old_fs);
    return result;
#endif
}

ssize_t ksu_kernel_write_compat(struct file *p, const void *buf, size_t count, loff_t *pos)
{
#if LINUX_VERSION_CODE >= KERNEL_VERSION(4, 14, 0) || defined(KSU_OPTIONAL_KERNEL_WRITE)
    return kernel_write(p, buf, count, pos);
#else // https://elixir.bootlin.com/linux/v4.14.336/source/fs/read_write.c#L512
    mm_segment_t old_fs;
    old_fs = get_fs();
    set_fs(get_ds());
    ssize_t res = vfs_write(p, (__force const char __user *)buf, count, pos);
    set_fs(old_fs);
    return res;
#endif
}

#if LINUX_VERSION_CODE >= KERNEL_VERSION(5, 8, 0) || defined(KSU_OPTIONAL_STRNCPY)
long ksu_strncpy_from_user_nofault(char *dst, const void __user *unsafe_addr, long count)
{
    return strncpy_from_user_nofault(dst, unsafe_addr, count);
}
#elif LINUX_VERSION_CODE >= KERNEL_VERSION(5, 3, 0)
long ksu_strncpy_from_user_nofault(char *dst, const void __user *unsafe_addr, long count)
{
    return strncpy_from_unsafe_user(dst, unsafe_addr, count);
}
#else
// Copied from: https://elixir.bootlin.com/linux/v4.9.337/source/mm/maccess.c#L201
long ksu_strncpy_from_user_nofault(char *dst, const void __user *unsafe_addr, long count)
{
    mm_segment_t old_fs = get_fs();
    long ret;

    if (unlikely(count <= 0))
        return 0;

    set_fs(USER_DS);
    pagefault_disable();
    ret = strncpy_from_user(dst, unsafe_addr, count);
    pagefault_enable();
    set_fs(old_fs);

    if (ret >= count) {
        ret = count;
        dst[ret - 1] = '\0';
    } else if (ret > 0) {
        ret++;
    }

    return ret;
}
#endif

#if LINUX_VERSION_CODE < KERNEL_VERSION(5, 9, 0)
__weak int path_mount(const char *dev_name, struct path *path, const char *type_page, unsigned long flags,
                      void *data_page)
{
    // 384 is enough
    char buf[384] = { 0 };
    mm_segment_t old_fs;
    long ret;

    // -1 on the size as implicit null termination
    // as we zero init the thing
    char *realpath = d_path(path, buf, sizeof(buf) - 1);
    if (IS_ERR(realpath))
        return PTR_ERR(realpath);
    if (!(realpath && realpath != buf))
        return -ENOENT;

    old_fs = get_fs();
    set_fs(KERNEL_DS);
    ret = do_mount(dev_name, (const char __user *)realpath, type_page, flags, data_page);
    set_fs(old_fs);
    return ret;
}
#endif

static void *__kvmalloc(size_t size, gfp_t flags)
{
#if LINUX_VERSION_CODE < KERNEL_VERSION(4, 12, 0)
    // https://elixir.bootlin.com/linux/v4.4.302/source/security/apparmor/lib.c#L79
    void *buffer = NULL;

    if (size == 0)
        return NULL;

    /* do not attempt kmalloc if we need more than 16 pages at once */
    if (size <= (16 * PAGE_SIZE))
        buffer = kmalloc(size, flags | GFP_NOIO | __GFP_NOWARN);
    if (!buffer) {
        if (flags & __GFP_ZERO)
            buffer = vzalloc(size);
        else
            buffer = vmalloc(size);
    }
    return buffer;
#else
    return kvmalloc(size, flags);
#endif
}

#if LINUX_VERSION_CODE < KERNEL_VERSION(6, 12, 0)
// https://elixir.bootlin.com/linux/v5.10.247/source/mm/util.c#L664
void *ksu_compat_kvrealloc(const void *p, size_t oldsize, size_t newsize, gfp_t flags)
{
    void *newp;

    if (oldsize >= newsize)
        return (void *)p;
    newp = __kvmalloc(newsize, flags);
    if (!newp)
        return NULL;
    memcpy(newp, p, oldsize);
    kvfree(p);
    return newp;
}
#endif

#if LINUX_VERSION_CODE < KERNEL_VERSION(4, 3, 0) && defined(CONFIG_KSU_SUSFS)
#error SUSFS is only support in kernel 4.3+
#endif

// https://github.com/torvalds/linux/commit/e73f8959af0439d114847eab5a8a5ce48f1217c4
// this feature include in 3.5, but from my test, we no need that for 3.5-
// directly call is enough
#if LINUX_VERSION_CODE >= KERNEL_VERSION(3, 5, 0)
#include <linux/task_work.h>
#include <linux/pid_namespace.h>
struct ksu_task_work_struct {
    struct callback_head cb;
    void (*callback)(void *);
    void *data;
};

static void ksu_task_work_dispatcher(struct callback_head *cb)
{
    struct ksu_task_work_struct *tw = container_of(cb, struct ksu_task_work_struct, cb);
    tw->callback(tw->data);
    kfree(tw);
}
#endif

#if LINUX_VERSION_CODE >= KERNEL_VERSION(3, 5, 0)
static int add_init_work(struct task_struct *tsk, struct callback_head *cb, bool wake)
{
#if LINUX_VERSION_CODE >= KERNEL_VERSION(5, 8, 0)
    return task_work_add(tsk, cb, wake ? TWA_SIGNAL : TWA_RESUME);
#else
    unsigned long flags;
    int ret = task_work_add(tsk, cb, TWA_RESUME);

    // no TWA_SIGNAL yet: interrupt its wait as the freezer does, get_signal() runs the work first
    if (!ret && wake && lock_task_sighand(tsk, &flags)) {
        signal_wake_up(tsk, 0);
        unlock_task_sighand(tsk, &flags);
    }
    return ret;
#endif
}
#endif

static int run_in_init(void (*callback)(void *), void *data, bool wake)
{
#if LINUX_VERSION_CODE >= KERNEL_VERSION(3, 5, 0)
    struct task_struct *tsk;
    int ret = 0;

    // pid 1 of the initial namespace, not of the caller's pid namespace
    rcu_read_lock();
    tsk = get_pid_task(find_pid_ns(1, &init_pid_ns), PIDTYPE_PID);
    rcu_read_unlock();
    if (!tsk) {
        pr_err("ksu run in init find init task err\n");
        return -ESRCH;
    }

    // GFP_ATOMIC here, i don't want think the caller is in atomic context or not
    struct ksu_task_work_struct *tw = kzalloc(sizeof(struct ksu_task_work_struct), GFP_ATOMIC);
    if (!tw) {
        pr_err("ksu run in init alloc tw err\n");
        ret = -ENOMEM;
        goto put_task;
    }

    tw->callback = callback;
    tw->data = data;
    tw->cb.func = ksu_task_work_dispatcher;

    ret = add_init_work(tsk, &tw->cb, wake);
    if (ret) {
        kfree(tw);
        pr_warn("ksu run in init add task_work failed\n");
    }

put_task:
    put_task_struct(tsk);
    return ret;
#else
    callback(data);
    return 0;
#endif
}

// 0 once the callback is queued (or run); otherwise it never runs and the caller still owns data
int ksu_run_in_init_if_possible(void (*callback)(void *), void *data)
{
    return run_in_init(callback, data, false);
}

// The same, but init is woken for it: after the start it can sleep for long. Its main loop waits
// again after an interruption, a suspend interrupts it in the same way.
int ksu_run_in_init_now(void (*callback)(void *), void *data)
{
    return run_in_init(callback, data, true);
}

struct key *init_session_keyring = NULL;
extern int install_session_keyring_to_cred(struct cred *, struct key *);

void setup_ksu_cred_session_keyring(void)
{
    if (ksu_get_session_keyring(ksu_cred)) {
        // if we have session_keyring, skip
        return;
    }

    if (init_session_keyring == NULL) {
        // if init_session_keyring is null, skip
        return;
    }

    install_session_keyring_to_cred(ksu_cred, init_session_keyring);

    pr_info("kernel_compat: %s: install init_session_keyring to ksu_cred\n", __func__);
}

#if LINUX_VERSION_CODE < KERNEL_VERSION(5, 9, 0)
__weak int path_umount(struct path *path, int flags)
{
    char buf[256];
    int ret = -ENOENT;

    char *usermnt = d_path(path, buf, sizeof(buf) - 1);
    if (IS_ERR(usermnt) || usermnt == buf)
        goto out;

    mm_segment_t old_fs = get_fs();
    set_fs(KERNEL_DS);
    ret = ksu_sys_umount((char __user *)usermnt, flags);
    set_fs(old_fs);

out: // release ref here! user_path_at increases it then only cleans for itself
    path_put(path);
    return ret;
}
#endif // < 5.9
