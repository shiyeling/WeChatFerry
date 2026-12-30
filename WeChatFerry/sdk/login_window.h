#pragma once

#include <windows.h>

namespace login_window
{

inline constexpr wchar_t WECHAT_LOGIN_WINDOW_CLASS[] = L"WeChatLoginWndForPC";
inline constexpr wchar_t WECHAT_MAIN_WINDOW_CLASS[]  = L"WeChatMainWndForPC";

HWND find_wechat_window(DWORD process_id, const wchar_t *window_class, bool require_visible = true);
bool is_supported_version();

} // namespace login_window
