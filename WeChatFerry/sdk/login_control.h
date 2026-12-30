#pragma once

#include <windows.h>

namespace login_control
{

int get_mode(DWORD process_id);
int click_login(DWORD process_id);
void reset();

} // namespace login_control
