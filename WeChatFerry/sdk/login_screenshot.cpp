#include "login_screenshot.h"

#include "login_window.h"

#include <cstring>
#include <limits>
#include <mutex>
#include <vector>

#include <gdiplus.h>
#include <objbase.h>

#pragma comment(lib, "gdiplus.lib")
#pragma comment(lib, "ole32.lib")

namespace
{

using namespace Gdiplus;

constexpr UINT PRINT_WINDOW_RENDER_FULL_CONTENT = 0x00000002;

std::mutex capture_mutex;

class CaptureSurface
{
public:
    CaptureSurface() = default;
    CaptureSurface(const CaptureSurface &) = delete;
    CaptureSurface &operator=(const CaptureSurface &) = delete;

    ~CaptureSurface()
    {
        if (old_bitmap_) {
            SelectObject(memory_dc_, old_bitmap_);
        }
        if (bitmap_) {
            DeleteObject(bitmap_);
        }
        if (memory_dc_) {
            DeleteDC(memory_dc_);
        }
        if (screen_dc_) {
            ReleaseDC(nullptr, screen_dc_);
        }
    }

    bool create(int width, int height)
    {
        screen_dc_ = GetDC(nullptr);
        if (!screen_dc_) {
            return false;
        }

        memory_dc_ = CreateCompatibleDC(screen_dc_);
        if (!memory_dc_) {
            return false;
        }

        BITMAPINFO bitmap_info               = { 0 };
        bitmap_info.bmiHeader.biSize         = sizeof(BITMAPINFOHEADER);
        bitmap_info.bmiHeader.biWidth        = width;
        bitmap_info.bmiHeader.biHeight       = -height;
        bitmap_info.bmiHeader.biPlanes       = 1;
        bitmap_info.bmiHeader.biBitCount     = 32;
        bitmap_info.bmiHeader.biCompression = BI_RGB;

        void *pixels = nullptr;
        bitmap_ = CreateDIBSection(screen_dc_, &bitmap_info, DIB_RGB_COLORS, &pixels, nullptr, 0);
        if (!bitmap_ || !pixels) {
            return false;
        }

        old_bitmap_ = SelectObject(memory_dc_, bitmap_);
        if (!old_bitmap_ || old_bitmap_ == HGDI_ERROR) {
            old_bitmap_ = nullptr;
            return false;
        }

        pixels_ = static_cast<BYTE *>(pixels);
        stride_ = width * 4;
        std::memset(pixels_, 0xFF, static_cast<size_t>(stride_) * height);
        return true;
    }

    HDC device_context() const { return memory_dc_; }
    BYTE *pixels() const { return pixels_; }
    int stride() const { return stride_; }

private:
    HDC screen_dc_      = nullptr;
    HDC memory_dc_      = nullptr;
    HBITMAP bitmap_     = nullptr;
    HGDIOBJ old_bitmap_ = nullptr;
    BYTE *pixels_       = nullptr;
    int stride_         = 0;
};

bool has_non_uniform_content(const BYTE *pixels, size_t byte_count)
{
    if (!pixels || byte_count < 8) {
        return false;
    }

    const auto *pixel_words = reinterpret_cast<const uint32_t *>(pixels);
    const size_t pixel_count = byte_count / sizeof(uint32_t);
    for (size_t i = 1; i < pixel_count; i++) {
        if (pixel_words[i] != pixel_words[0]) {
            return true;
        }
    }
    return false;
}

bool encode_png(const CaptureSurface &surface, int width, int height, std::vector<std::uint8_t> &output)
{
    if (!surface.pixels() || width <= 0 || height <= 0) {
        return false;
    }

    CLSID png_encoder;
    if (FAILED(CLSIDFromString(L"{557CF406-1A04-11D3-9A73-0000F81EF32E}", &png_encoder))) {
        return false;
    }

    IStream *stream = nullptr;
    if (FAILED(CreateStreamOnHGlobal(nullptr, TRUE, &stream)) || !stream) {
        return false;
    }

    bool encoded = false;
    {
        Bitmap bitmap(width, height, surface.stride(), PixelFormat32bppRGB, surface.pixels());
        if (bitmap.GetLastStatus() == Ok
            && bitmap.Save(stream, &png_encoder, nullptr) == Ok) {
            STATSTG stats = { 0 };
            LARGE_INTEGER beginning = { 0 };
            if (SUCCEEDED(stream->Stat(&stats, STATFLAG_NONAME))
                && stats.cbSize.QuadPart > 0
                && static_cast<ULONGLONG>(stats.cbSize.QuadPart)
                       <= static_cast<ULONGLONG>((std::numeric_limits<ULONG>::max)())
                && SUCCEEDED(stream->Seek(beginning, STREAM_SEEK_SET, nullptr))) {
                const ULONG size = static_cast<ULONG>(stats.cbSize.QuadPart);
                output.resize(size);
                ULONG bytes_read = 0;
                encoded = SUCCEEDED(stream->Read(output.data(), size, &bytes_read))
                          && bytes_read == size;
            }
        }
    }
    stream->Release();

    if (!encoded) {
        output.clear();
    }
    return encoded;
}

} // namespace

namespace login_screenshot
{

std::vector<std::uint8_t> capture_png(DWORD process_id)
{
    std::lock_guard<std::mutex> lock(capture_mutex);

    HWND login_window_handle = login_window::find_wechat_window(
        process_id, login_window::WECHAT_LOGIN_WINDOW_CLASS);
    if (!login_window_handle || IsIconic(login_window_handle)) {
        return {};
    }

    RECT client_rect = { 0 };
    if (!GetClientRect(login_window_handle, &client_rect)) {
        return {};
    }

    const int width  = client_rect.right - client_rect.left;
    const int height = client_rect.bottom - client_rect.top;
    if (width <= 0 || height <= 0) {
        return {};
    }

    CaptureSurface surface;
    if (!surface.create(width, height)) {
        return {};
    }

    const size_t pixel_bytes = static_cast<size_t>(surface.stride()) * height;

    // PW_RENDERFULLCONTENT captures DWM-rendered content. A successful call can
    // still contain an uninitialized frame, so retry with the legacy flag when
    // the result is completely uniform.
    bool rendered = PrintWindow(login_window_handle, surface.device_context(),
                                PW_CLIENTONLY | PRINT_WINDOW_RENDER_FULL_CONTENT)
                        != FALSE
                    && has_non_uniform_content(surface.pixels(), pixel_bytes);
    if (!rendered) {
        std::memset(surface.pixels(), 0xFF, pixel_bytes);
        rendered = PrintWindow(login_window_handle, surface.device_context(), PW_CLIENTONLY) != FALSE
                   && has_non_uniform_content(surface.pixels(), pixel_bytes);
    }
    if (!rendered) {
        return {};
    }

    std::vector<std::uint8_t> png;
    return encode_png(surface, width, height, png) ? png : std::vector<std::uint8_t> {};
}

} // namespace login_screenshot
