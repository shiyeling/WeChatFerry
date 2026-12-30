#pragma once

enum WxLoginMode {
    WX_LOGIN_MODE_UNSUPPORTED_VERSION   = -1,
    WX_LOGIN_MODE_UNAVAILABLE           = 0,
    WX_LOGIN_MODE_QR_REQUIRED           = 1,
    WX_LOGIN_MODE_QUICK_LOGIN_AVAILABLE = 2,
    WX_LOGIN_MODE_LOGGING_IN            = 3,
    WX_LOGIN_MODE_LOGGED_IN             = 4,
};

enum WxClickLoginResult {
    WX_LOGIN_ACTION_FAILED              = -2,
    WX_LOGIN_ACTION_UNSUPPORTED_VERSION = -1,
    WX_LOGIN_ACTION_OK                  = 0,
    WX_LOGIN_ACTION_ALREADY_LOGGED_IN   = 1,
    WX_LOGIN_ACTION_NOT_AVAILABLE       = 2,
    WX_LOGIN_ACTION_BUSY                = 3,
    WX_LOGIN_ACTION_WINDOW_NOT_FOUND    = 4,
};

extern "C" {
__declspec(dllexport) int WxInitSDK(bool debug, int port);
__declspec(dllexport) int WxDestroySDK();
// Returns the current WeChat login mode without exposing account or QR data.
__declspec(dllexport) int WxGetLoginMode();
// Dispatches one click on the one-click login button, when available.
// A zero result means the click was dispatched, not that login completed.
__declspec(dllexport) int WxClickLogin();
// Captures the WeChat login window client area and returns its PNG bytes as a
// pure Base64 string. The returned string is owned by the DLL and is valid until
// the next call on the same thread. Returns an empty string when no login window
// is available.
__declspec(dllexport) const char* GetScreenshot();
}
