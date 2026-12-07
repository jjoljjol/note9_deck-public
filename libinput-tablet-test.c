/* libinput-tablet-test.c — libinput이 태블릿을 보는지 직접 확인한다.
 * Hyprland를 거치지 않고 libinput API로 장치를 열거해서,
 * 태블릿 capability(LIBINPUT_DEVICE_CAP_TABLET)가 있는 장치가 있는지 본다.
 * 컴파일: gcc libinput-tablet-test.c -o libinput-tablet-test -linput -ludev
 * 실행: ./libinput-tablet-test
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <libinput.h>
#include <libudev.h>

static int open_restricted(const char *path, int flags, void *user_data) {
    int fd = open(path, flags);
    return fd < 0 ? -errno : fd;
}
static void close_restricted(int fd, void *user_data) {
    close(fd);
}
static const struct libinput_interface interface = {
    .open_restricted = open_restricted,
    .close_restricted = close_restricted,
};

int main(void) {
    struct udev *udev = udev_new();
    if (!udev) { fprintf(stderr, "udev_new failed\n"); return 1; }
    struct libinput *li = libinput_udev_create_context(&interface, NULL, udev);
    if (!li) { fprintf(stderr, "libinput_udev_create_context failed\n"); return 1; }
    if (libinput_udev_assign_seat(li, "seat0") != 0) {
        fprintf(stderr, "libinput_udev_assign_seat failed\n");
        return 1;
    }
    /* 초기 열거: 기존 장치가 DEVICE_ADDED 이벤트로 온다. 2초간 수집 */
    int tablets = 0, total = 0;
    for (int i = 0; i < 40; i++) {
        libinput_dispatch(li);
        struct libinput_event *ev;
        while ((ev = libinput_get_event(li)) != NULL) {
            if (libinput_event_get_type(ev) == LIBINPUT_EVENT_DEVICE_ADDED) {
                struct libinput_device *dev = libinput_event_get_device(ev);
                const char *name = libinput_device_get_name(dev);
                const char *syspath = libinput_device_get_sysname(dev);
                int is_tablet = libinput_device_has_capability(dev, LIBINPUT_DEVICE_CAP_TABLET_TOOL);
                int is_pointer = libinput_device_has_capability(dev, LIBINPUT_DEVICE_CAP_POINTER);
                int is_keyboard = libinput_device_has_capability(dev, LIBINPUT_DEVICE_CAP_KEYBOARD);
                printf("dev: %-32s sys=%-12s tablet=%d pointer=%d keyboard=%d\n",
                       name ? name : "(null)", syspath ? syspath : "(null)",
                       is_tablet, is_pointer, is_keyboard);
                total++;
                if (is_tablet) tablets++;
            }
            libinput_event_destroy(ev);
        }
        usleep(50000);
    }
    printf("----\ntotal devices: %d, tablets: %d\n", total, tablets);
    libinput_unref(li);
    udev_unref(udev);
    return 0;
}
