#pragma once

#include <cstdint>
#include <vector>

#include <windows.h>

namespace login_screenshot
{

// Captures the client area of the WeChat login window owned by process_id and
// encodes it as PNG in memory. Returns an empty vector when the login window is
// unavailable or cannot be rendered.
std::vector<std::uint8_t> capture_png(DWORD process_id);

} // namespace login_screenshot
