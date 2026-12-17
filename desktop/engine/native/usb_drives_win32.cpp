// PC-only Windows removable & USB-bus mass storage drive enumeration.
// Detects both DRIVE_REMOVABLE (classic thumb drives, SD card readers) and DRIVE_FIXED
// drives attached over BusTypeUsb (UASP flash drives & USB SSDs) via IOCTL_STORAGE_QUERY_PROPERTY.
#include <jni.h>
#include <windows.h>
#include <winioctl.h>

#include <cstdio>
#include <cwctype>
#include <string>
#include <vector>

namespace {

WCHAR getSystemDriveLetter() {
    WCHAR winDir[MAX_PATH + 1]{};
    UINT len = GetWindowsDirectoryW(winDir, MAX_PATH);
    if (len >= 2 && winDir[1] == L':') {
        return static_cast<WCHAR>(std::towupper(winDir[0]));
    }
    return L'C';
}

bool isUsbBusDrive(WCHAR driveLetter) {
    WCHAR volPath[8] = { L'\\', L'\\', L'.', L'\\', driveLetter, L':', L'\0', L'\0' };
    HANDLE h = CreateFileW(
        volPath,
        0,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        nullptr,
        OPEN_EXISTING,
        0,
        nullptr);
    if (h == INVALID_HANDLE_VALUE) {
        return false;
    }

    STORAGE_PROPERTY_QUERY query{};
    query.PropertyId = StorageDeviceProperty;
    query.QueryType = PropertyStandardQuery;

    BYTE buf[1024]{};
    DWORD returned = 0;
    BOOL ok = DeviceIoControl(
        h,
        IOCTL_STORAGE_QUERY_PROPERTY,
        &query,
        sizeof(query),
        buf,
        sizeof(buf),
        &returned,
        nullptr);
    CloseHandle(h);

    if (!ok || returned < sizeof(STORAGE_DEVICE_DESCRIPTOR)) {
        return false;
    }
    const auto* desc = reinterpret_cast<const STORAGE_DEVICE_DESCRIPTOR*>(buf);
    return desc->BusType == BusTypeUsb;
}

std::wstring sanitizeField(const WCHAR* raw) {
    std::wstring out;
    if (!raw) return out;
    for (const WCHAR* p = raw; *p != L'\0'; ++p) {
        WCHAR ch = *p;
        if (ch == L'\t' || ch == L'\r' || ch == L'\n') {
            out.push_back(L' ');
        } else {
            out.push_back(ch);
        }
    }
    return out;
}

}  // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_io_github_mathumaker_yaps_desktop_engine_WinUsbDriveNative_nativeListRemovableDrives(
    JNIEnv* env, jclass /* clazz */) {
    const WCHAR sysDrive = getSystemDriveLetter();
    const DWORD drivesMask = GetLogicalDrives();
    std::vector<std::wstring> entries;

    for (int i = 0; i < 26; ++i) {
        if ((drivesMask & (1u << i)) == 0) {
            continue;
        }
        const WCHAR letter = static_cast<WCHAR>(L'A' + i);
        if (letter == L'C' || letter == sysDrive) {
            continue;
        }

        const WCHAR root[4] = { letter, L':', L'\\', L'\0' };
        const UINT driveType = GetDriveTypeW(root);
        const bool isUsb = (driveType == DRIVE_REMOVABLE) ||
                           (driveType == DRIVE_FIXED && isUsbBusDrive(letter));
        if (!isUsb) {
            continue;
        }

        WCHAR labelBuf[MAX_PATH + 1]{};
        WCHAR fsBuf[MAX_PATH + 1]{};
        DWORD serialNum = 0;
        // Fails with ERROR_NOT_READY on empty card-reader slots; skip unmounted media.
        if (!GetVolumeInformationW(root, labelBuf, MAX_PATH, &serialNum, nullptr, nullptr, fsBuf, MAX_PATH)) {
            continue;
        }

        ULARGE_INTEGER freeBytesAvail{};
        ULARGE_INTEGER totalBytes{};
        if (!GetDiskFreeSpaceExW(root, &freeBytesAvail, &totalBytes, nullptr)) {
            freeBytesAvail.QuadPart = 0;
            totalBytes.QuadPart = 0;
        }

        WCHAR serialBuf[16]{};
        std::swprintf(
            serialBuf,
            16,
            L"%04X-%04X",
            static_cast<unsigned int>((serialNum >> 16) & 0xFFFFu),
            static_cast<unsigned int>(serialNum & 0xFFFFu));

        std::wstring line;
        line.reserve(128);
        line.append(root);
        line.push_back(L'\t');
        line.append(sanitizeField(labelBuf));
        line.push_back(L'\t');
        line.append(serialBuf);
        line.push_back(L'\t');
        line.append(sanitizeField(fsBuf));
        line.push_back(L'\t');
        line.append(std::to_wstring(freeBytesAvail.QuadPart));
        line.push_back(L'\t');
        line.append(std::to_wstring(totalBytes.QuadPart));
        entries.push_back(std::move(line));
    }

    jclass strClass = env->FindClass("java/lang/String");
    if (!strClass) {
        return nullptr;
    }
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(entries.size()), strClass, nullptr);
    if (!result) {
        return nullptr;
    }
    for (jsize idx = 0; idx < static_cast<jsize>(entries.size()); ++idx) {
        const std::wstring& s = entries[idx];
        jstring jstr = env->NewString(reinterpret_cast<const jchar*>(s.c_str()), static_cast<jsize>(s.size()));
        if (!jstr) {
            return nullptr;
        }
        env->SetObjectArrayElement(result, idx, jstr);
        env->DeleteLocalRef(jstr);
    }
    return result;
}
