/*
 * PhoneBridgeTPProtocol.h - interface between PhoneBridge PC app and the
 * PhoneBridge UMDF2 Virtual Precision Touchpad driver.
 *
 * Purely software virtual touchpad: UMDF2 user-mode DLL hosted in WUDFHost.exe,
 * backed by Windows' inbox Virtual HID Framework (vhf.sys via hidvhf.inf and VhfUm.dll).
 * No kernel-mode driver binary (.sys) ships in this package; no test-signing or
 * Secure Boot changes are needed.
 *
 * Lifecycle & per-handle ownership design adapted from NexusHid (Apache-2.0,
 * https://github.com/melih3774/Nexus) and WinUHid (MIT, https://github.com/cgutman/WinUHid).
 */
#pragma once

#ifdef _KERNEL_MODE
#include <ntdef.h>
#else
#include <windows.h>
#endif

/* {B7E4C2A1-3D59-4F68-9C21-8A6E5D0F1B23} - control interface opened by PhoneBridge.exe */
DEFINE_GUID(GUID_DEVINTERFACE_PHONEBRIDGE_TP,
    0xb7e4c2a1, 0x3d59, 0x4f68, 0x9c, 0x21, 0x8a, 0x6e, 0x5d, 0x0f, 0x1b, 0x23);

#define PBTP_PROTOCOL_VERSION   1u
#define PBTP_DRIVER_VERSION     0x01020400u /* 1.2.4.0 */
#define PBTP_VENDOR_ID          0x5042u     /* 'PB' */
#define PBTP_PRODUCT_ID         0x5450u     /* 'TP' */
#define PBTP_VERSION_NUMBER     0x0104u

#define PBTP_MAX_REPORT_LENGTH  512u
#define PBTP_INPUT_REPORT_ID    1u
#define PBTP_MAX_CONTACTS       5u

/* Driver-owned slot states */
typedef enum _PBTP_SLOT_STATE {
    PbtpSlotAbsent  = 0,
    PbtpSlotReady   = 1,
    PbtpSlotFailed  = 2
} PBTP_SLOT_STATE;

#define PBTP_IOCTL_BASE 0x840u
#define PBTP_CTL_CODE(index) CTL_CODE(FILE_DEVICE_UNKNOWN, PBTP_IOCTL_BASE + (index), METHOD_BUFFERED, FILE_WRITE_ACCESS)

#define IOCTL_PBTP_GET_INFO  PBTP_CTL_CODE(0)
#define IOCTL_PBTP_ATTACH    PBTP_CTL_CODE(1)
#define IOCTL_PBTP_SUBMIT    PBTP_CTL_CODE(2)
#define IOCTL_PBTP_DETACH    PBTP_CTL_CODE(3)
#define IOCTL_PBTP_RELEASE   PBTP_CTL_CODE(4) /* release all contacts, keep device attached */

#include <pshpack1.h>

typedef struct _PBTP_INFO_REPLY {
    UINT32 ProtocolVersion;
    UINT32 DriverVersion;
    UINT32 State;       /* PBTP_SLOT_STATE for caller-owned device, or any attached */
    UINT32 InputMode;   /* 0 = mouse mode, 3 = precision touchpad mode */
} PBTP_INFO_REPLY;

typedef struct _PBTP_ATTACH_REPLY {
    UINT32 State;
    NTSTATUS Status;
} PBTP_ATTACH_REPLY;

typedef struct _PBTP_SUBMIT_REQUEST {
    UINT32 ProtocolVersion;
    UINT32 ReportLength; /* exact byte length including report ID byte */
    UINT8  Report[PBTP_MAX_REPORT_LENGTH];
} PBTP_SUBMIT_REQUEST;

#include <poppack.h>
