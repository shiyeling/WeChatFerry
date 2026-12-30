#include "login_control.h"

#include "sdk.h"

#include <oleacc.h>
#include <oleauto.h>
#include <objbase.h>

#include <chrono>
#include <cwctype>
#include <mutex>
#include <string>

#include "login_window.h"

#pragma comment(lib, "oleacc.lib")

namespace
{

constexpr GUID IID_ACCESSIBLE = {
    0x618736e0,
    0x3c3d,
    0x11cf,
    { 0x81, 0x0c, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71 },
};
constexpr long MAX_ACCESSIBLE_DEPTH = 16;
constexpr long MAX_ACCESSIBLE_NODES = 600;
constexpr std::chrono::seconds LOGIN_PENDING_TIMEOUT(12);

std::mutex control_mutex;
bool login_pending = false;
std::chrono::steady_clock::time_point login_pending_until;

template <typename T>
class com_ptr
{
public:
    ~com_ptr() { reset(); }

    T *get() const { return pointer_; }
    T **put()
    {
        reset();
        return &pointer_;
    }

    T *operator->() const { return pointer_; }

private:
    void reset()
    {
        if (pointer_) {
            pointer_->Release();
            pointer_ = nullptr;
        }
    }

    T *pointer_ = nullptr;
};

class com_scope
{
public:
    com_scope()
    {
        const HRESULT result = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
        should_uninitialize_ = SUCCEEDED(result);
        initialized_          = should_uninitialize_ || result == RPC_E_CHANGED_MODE;
    }

    ~com_scope()
    {
        if (should_uninitialize_) {
            CoUninitialize();
        }
    }

    bool initialized() const { return initialized_; }

private:
    bool initialized_        = false;
    bool should_uninitialize_ = false;
};

class dpi_aware_scope
{
public:
    dpi_aware_scope()
    {
        previous_ = SetThreadDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }

    ~dpi_aware_scope()
    {
        if (previous_) {
            SetThreadDpiAwarenessContext(previous_);
        }
    }

private:
    DPI_AWARENESS_CONTEXT previous_ = nullptr;
};

struct AccessibleNodeInfo {
    std::wstring name;
    long role             = -1;
    long state            = 0;
    RECT screen_rectangle = { 0 };
    bool has_location     = false;
};

struct LoginWindowSearch {
    bool quick_login_available = false;
    bool qr_required           = false;
    RECT quick_button_rect     = { 0 };
    long visited_nodes         = 0;
};

VARIANT make_child_variant(long child_id)
{
    VARIANT child;
    VariantInit(&child);
    child.vt   = VT_I4;
    child.lVal = child_id;
    return child;
}

std::wstring normalize_label(const std::wstring &value)
{
    std::wstring normalized;
    normalized.reserve(value.size());
    for (wchar_t character : value) {
        if (!iswspace(character)) {
            normalized.push_back(character);
        }
    }
    return normalized;
}

bool contains_label(const std::wstring &value, const wchar_t *needle)
{
    return value.find(needle) != std::wstring::npos;
}

bool is_quick_login_label(const std::wstring &label)
{
    return label == L"登录" || label == L"进入微信" || label == L"登录微信" || label == L"进入登录";
}

bool is_qr_label(const std::wstring &label)
{
    return contains_label(label, L"扫码登录") || contains_label(label, L"二维码登录") || label == L"二维码";
}

bool is_blocked_state(long state)
{
    constexpr long blocked = STATE_SYSTEM_UNAVAILABLE | STATE_SYSTEM_INVISIBLE | STATE_SYSTEM_OFFSCREEN;
    return (state & blocked) != 0;
}

AccessibleNodeInfo read_accessible_node(IAccessible *accessible, long child_id)
{
    AccessibleNodeInfo info;
    VARIANT child = make_child_variant(child_id);

    BSTR name = nullptr;
    if (SUCCEEDED(accessible->get_accName(child, &name)) && name) {
        info.name.assign(name, SysStringLen(name));
        SysFreeString(name);
    }

    VARIANT role;
    VariantInit(&role);
    if (SUCCEEDED(accessible->get_accRole(child, &role))) {
        if (role.vt == VT_I4) {
            info.role = role.lVal;
        } else if (role.vt == VT_I2) {
            info.role = role.iVal;
        }
    }
    VariantClear(&role);

    VARIANT state;
    VariantInit(&state);
    if (SUCCEEDED(accessible->get_accState(child, &state))) {
        if (state.vt == VT_I4) {
            info.state = state.lVal;
        } else if (state.vt == VT_I2) {
            info.state = state.iVal;
        }
    }
    VariantClear(&state);

    return info;
}

bool read_accessible_location(IAccessible *accessible, long child_id, RECT *rectangle)
{
    VARIANT child = make_child_variant(child_id);
    long left = 0, top = 0, width = 0, height = 0;
    if (FAILED(accessible->accLocation(&left, &top, &width, &height, child))
        || width <= 0 || height <= 0) {
        return false;
    }

    rectangle->left   = left;
    rectangle->top    = top;
    rectangle->right  = left + width;
    rectangle->bottom = top + height;
    return true;
}

void inspect_accessible(IAccessible *accessible, long child_id, long depth, LoginWindowSearch &search)
{
    if (search.quick_login_available || depth > MAX_ACCESSIBLE_DEPTH
        || search.visited_nodes >= MAX_ACCESSIBLE_NODES) {
        return;
    }
    search.visited_nodes++;

    const AccessibleNodeInfo info = read_accessible_node(accessible, child_id);
    const std::wstring normalized  = normalize_label(info.name);
    const bool blocked             = is_blocked_state(info.state);

    if (!blocked && info.role == ROLE_SYSTEM_PUSHBUTTON && is_quick_login_label(normalized)) {
        RECT location = { 0 };
        if (read_accessible_location(accessible, child_id, &location)) {
            search.quick_login_available = true;
            search.quick_button_rect     = location;
            return;
        }
    }

    if (!blocked && is_qr_label(normalized)
        && (info.role == ROLE_SYSTEM_TEXT || info.role == ROLE_SYSTEM_PUSHBUTTON)) {
        search.qr_required = true;
    }

    if (child_id != CHILDID_SELF) {
        return;
    }

    long child_count = 0;
    if (FAILED(accessible->get_accChildCount(&child_count)) || child_count <= 0) {
        return;
    }

    for (long index = 1; index <= child_count && !search.quick_login_available; index++) {
        VARIANT child = make_child_variant(index);
        IDispatch *dispatch = nullptr;
        const HRESULT result = accessible->get_accChild(child, &dispatch);
        if (SUCCEEDED(result) && dispatch) {
            com_ptr<IAccessible> child_accessible;
            if (SUCCEEDED(dispatch->QueryInterface(IID_ACCESSIBLE,
                                                   reinterpret_cast<void **>(child_accessible.put())))) {
                inspect_accessible(child_accessible.get(), CHILDID_SELF, depth + 1, search);
            }
            dispatch->Release();
        } else if (result == S_FALSE) {
            inspect_accessible(accessible, index, depth + 1, search);
        }
    }
}

LoginWindowSearch inspect_login_window(HWND login_window)
{
    LoginWindowSearch search;
    com_scope com;
    if (!com.initialized()) {
        return search;
    }

    com_ptr<IAccessible> accessible;
    if (FAILED(AccessibleObjectFromWindow(
            login_window, static_cast<DWORD>(OBJID_CLIENT), IID_ACCESSIBLE,
            reinterpret_cast<void **>(accessible.put())))) {
        return search;
    }

    inspect_accessible(accessible.get(), CHILDID_SELF, 0, search);
    return search;
}

bool send_window_message(HWND window, UINT message, WPARAM wparam, LPARAM lparam)
{
    DWORD_PTR result = 0;
    return SendMessageTimeoutW(
               window, message, wparam, lparam, SMTO_ABORTIFHUNG | SMTO_BLOCK, 1500, &result)
           != 0;
}

bool click_screen_rectangle(HWND window, const RECT &screen_rectangle)
{
    POINT click_point {
        screen_rectangle.left + (screen_rectangle.right - screen_rectangle.left) / 2,
        screen_rectangle.top + (screen_rectangle.bottom - screen_rectangle.top) / 2,
    };
    if (!ScreenToClient(window, &click_point)) {
        return false;
    }

    RECT client_rectangle = { 0 };
    if (!GetClientRect(window, &client_rectangle)
        || click_point.x < client_rectangle.left || click_point.x >= client_rectangle.right
        || click_point.y < client_rectangle.top || click_point.y >= client_rectangle.bottom) {
        return false;
    }

    const LPARAM position = MAKELPARAM(click_point.x, click_point.y);
    return send_window_message(window, WM_MOUSEMOVE, 0, position)
           && send_window_message(window, WM_LBUTTONDOWN, MK_LBUTTON, position)
           && send_window_message(window, WM_LBUTTONUP, 0, position);
}

bool pending_login_active(std::chrono::steady_clock::time_point now)
{
    if (!login_pending) {
        return false;
    }
    if (now < login_pending_until) {
        return true;
    }
    login_pending = false;
    return false;
}

void clear_pending_login()
{
    login_pending = false;
}

} // namespace

namespace login_control
{

int get_mode(DWORD process_id)
{
    std::lock_guard<std::mutex> lock(control_mutex);
    if (process_id == 0) {
        clear_pending_login();
        return WX_LOGIN_MODE_UNAVAILABLE;
    }
    if (!login_window::is_supported_version()) {
        clear_pending_login();
        return WX_LOGIN_MODE_UNSUPPORTED_VERSION;
    }

    if (login_window::find_wechat_window(
            process_id, login_window::WECHAT_MAIN_WINDOW_CLASS, false)) {
        clear_pending_login();
        return WX_LOGIN_MODE_LOGGED_IN;
    }

    if (pending_login_active(std::chrono::steady_clock::now())) {
        return WX_LOGIN_MODE_LOGGING_IN;
    }

    HWND login_window = login_window::find_wechat_window(
        process_id, login_window::WECHAT_LOGIN_WINDOW_CLASS);
    if (!login_window || IsIconic(login_window)) {
        return WX_LOGIN_MODE_UNAVAILABLE;
    }

    const LoginWindowSearch search = inspect_login_window(login_window);
    if (search.quick_login_available) {
        return WX_LOGIN_MODE_QUICK_LOGIN_AVAILABLE;
    }
    if (search.qr_required) {
        return WX_LOGIN_MODE_QR_REQUIRED;
    }
    return WX_LOGIN_MODE_UNAVAILABLE;
}

int click_login(DWORD process_id)
{
    std::lock_guard<std::mutex> lock(control_mutex);
    if (process_id == 0) {
        return WX_LOGIN_ACTION_WINDOW_NOT_FOUND;
    }
    if (!login_window::is_supported_version()) {
        return WX_LOGIN_ACTION_UNSUPPORTED_VERSION;
    }

    if (login_window::find_wechat_window(
            process_id, login_window::WECHAT_MAIN_WINDOW_CLASS, false)) {
        clear_pending_login();
        return WX_LOGIN_ACTION_ALREADY_LOGGED_IN;
    }

    const auto now = std::chrono::steady_clock::now();
    if (pending_login_active(now)) {
        return WX_LOGIN_ACTION_BUSY;
    }

    HWND login_window = login_window::find_wechat_window(
        process_id, login_window::WECHAT_LOGIN_WINDOW_CLASS);
    if (!login_window || IsIconic(login_window)) {
        return WX_LOGIN_ACTION_WINDOW_NOT_FOUND;
    }

    dpi_aware_scope dpi_scope;
    const LoginWindowSearch search = inspect_login_window(login_window);
    if (!search.quick_login_available) {
        return WX_LOGIN_ACTION_NOT_AVAILABLE;
    }
    if (!click_screen_rectangle(login_window, search.quick_button_rect)) {
        return WX_LOGIN_ACTION_FAILED;
    }

    login_pending       = true;
    login_pending_until = now + LOGIN_PENDING_TIMEOUT;
    return WX_LOGIN_ACTION_OK;
}

void reset()
{
    std::lock_guard<std::mutex> lock(control_mutex);
    clear_pending_login();
}

} // namespace login_control
