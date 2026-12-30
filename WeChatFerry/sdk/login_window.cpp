#include "login_window.h"

#include <string>

#include "util.h"

namespace
{

constexpr char SUPPORTED_WECHAT_VERSION[] = "3.9.12.51";

struct WindowSearch {
    DWORD process_id;
    const wchar_t *window_class;
    bool require_visible;
    HWND window;
};

BOOL CALLBACK find_window_callback(HWND window, LPARAM context)
{
    auto *search = reinterpret_cast<WindowSearch *>(context);
    if (!search || !search->window_class) {
        return TRUE;
    }
    if (search->require_visible && !IsWindowVisible(window)) {
        return TRUE;
    }

    DWORD window_process_id = 0;
    GetWindowThreadProcessId(window, &window_process_id);
    if (window_process_id != search->process_id) {
        return TRUE;
    }

    wchar_t class_name[64] = { 0 };
    if (GetClassNameW(window, class_name, _countof(class_name)) == 0
        || wcscmp(class_name, search->window_class) != 0) {
        return TRUE;
    }

    search->window = window;
    return FALSE;
}

} // namespace

namespace login_window
{

HWND find_wechat_window(DWORD process_id, const wchar_t *window_class, bool require_visible)
{
    if (process_id == 0 || !window_class) {
        return nullptr;
    }

    WindowSearch search { process_id, window_class, require_visible, nullptr };
    EnumWindows(find_window_callback, reinterpret_cast<LPARAM>(&search));
    return search.window;
}

bool is_supported_version()
{
    return util::get_wechat_version() == SUPPORTED_WECHAT_VERSION;
}

} // namespace login_window
