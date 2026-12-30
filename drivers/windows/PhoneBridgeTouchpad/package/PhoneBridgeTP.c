/*
 * PhoneBridgeTP.c - UMDF2 user-mode Virtual Precision Touchpad source driver.
 *
 * Publishes one virtual Precision Touchpad (HID Usage Page 0x0D, Usage 0x05) per
 * owning client file handle via Windows' inbox Virtual HID Framework (VhfUm.dll /
 * vhf.sys). Runs inside WUDFHost.exe in user mode: no .sys binary, no kernel code.
 *
 * Lifecycle & per-file ownership architecture adapted from NexusHid (Apache-2.0,
 * Copyright (c) 2026 Nexus contributors, https://github.com/melih3774/Nexus) and
 * WinUHid (MIT, Copyright (c) 2025 Cameron Gutman). See third-party/notices.txt.
 *
 * The C runtime is intentionally NOT linked dynamically (no VCRUNTIME140 dependency):
 * memset/memcpy/memmove/memcmp are provided locally so the DLL loads on clean Windows.
 */

#include <initguid.h>
#include <windows.h>
#include <wdf.h>
#include <hidclass.h>
#include <vhf.h>
#include <ntstatus.h>

#include "../PhoneBridgeTPProtocol.h"
#include "PtpReportDescriptor.h"

#define PBTP_POOL_TAG 'tBPP'

/* Minimal freestanding CRT helpers (compiler builtins may emit calls to these). */
void* __cdecl memset(void* dest, int c, size_t count)
{
    unsigned char* p = (unsigned char*)dest;
    while (count--) *p++ = (unsigned char)c;
    return dest;
}

void* __cdecl memcpy(void* dest, const void* src, size_t count)
{
    unsigned char* d = (unsigned char*)dest;
    const unsigned char* s = (const unsigned char*)src;
    while (count--) *d++ = *s++;
    return dest;
}

void* __cdecl memmove(void* dest, const void* src, size_t count)
{
    unsigned char* d = (unsigned char*)dest;
    const unsigned char* s = (const unsigned char*)src;
    if (d < s) {
        while (count--) *d++ = *s++;
    } else if (d > s) {
        d += count; s += count;
        while (count--) *--d = *--s;
    }
    return dest;
}

int __cdecl memcmp(const void* a, const void* b, size_t count)
{
    const unsigned char* x = (const unsigned char*)a;
    const unsigned char* y = (const unsigned char*)b;
    while (count--) {
        if (*x != *y) return (int)*x - (int)*y;
        x++; y++;
    }
    return 0;
}

/* Fixed container id shared by the virtual touchpad instance. */
static const GUID PbtpContainerId = {
    0xb7e4c2a2, 0x3d59, 0x4f68, { 0x9c, 0x21, 0x8a, 0x6e, 0x5d, 0x0f, 0x1b, 0x23 }
};

typedef struct _PBTP_SLOT {
    VHFHANDLE   VhfHandle;
    UINT32      State;          /* PBTP_SLOT_STATE */
    UINT32      InputMode;      /* 0 = mouse collection, 3 = touchpad collection */
    UINT32      FunctionSwitch; /* bit0 surface switch, bit1 button switch */
    volatile LONG NeedNeutral;  /* set by SetFeature mode change; consumed by IOCTL */
    WDFFILEOBJECT Owner;
    USHORT      LastScanTime;
} PBTP_SLOT;

typedef struct _PBTP_CONTROL_CONTEXT {
    WDFDEVICE   Device;
    WDFWAITLOCK Lock;
    WDFIOTARGET IoTarget;       /* opened once via WdfIoTargetOpenLocalTargetByFile */
    PBTP_SLOT   Slot;
} PBTP_CONTROL_CONTEXT;

WDF_DECLARE_CONTEXT_TYPE_WITH_NAME(PBTP_CONTROL_CONTEXT, PbtpGetControlContext)

EVT_WDF_DRIVER_DEVICE_ADD        PbtpEvtDriverDeviceAdd;
EVT_WDF_IO_QUEUE_IO_DEVICE_CONTROL PbtpEvtIoDeviceControl;
EVT_WDF_DEVICE_CONTEXT_CLEANUP   PbtpEvtDeviceCleanup;
EVT_WDF_FILE_CLEANUP             PbtpEvtFileCleanup;

static VOID PbtpEvtGetFeature(
    _In_ PVOID VhfClientContext,
    _In_ VHFOPERATIONHANDLE VhfOperationHandle,
    _In_opt_ PVOID VhfOperationContext,
    _In_ PHID_XFER_PACKET HidTransferPacket);

static VOID PbtpEvtSetFeature(
    _In_ PVOID VhfClientContext,
    _In_ VHFOPERATIONHANDLE VhfOperationHandle,
    _In_opt_ PVOID VhfOperationContext,
    _In_ PHID_XFER_PACKET HidTransferPacket);

/* ---------------- Small helpers ---------------- */

static VOID PbtpSubmitNeutralLocked(_Inout_ PBTP_SLOT* Slot)
{
    UINT8 report[PBTP_INPUT_REPORT_LEN];
    HID_XFER_PACKET packet;

    if (Slot->State != PbtpSlotReady || Slot->VhfHandle == NULL) return;

    RtlZeroMemory(report, sizeof(report));
    report[0] = PBTP_REPORT_ID_TOUCHPAD;

    RtlZeroMemory(&packet, sizeof(packet));
    packet.reportId = PBTP_REPORT_ID_TOUCHPAD;
    packet.reportBuffer = report;
    packet.reportBufferLen = sizeof(report);
    (VOID)VhfReadReportSubmit(Slot->VhfHandle, &packet);
    Slot->LastScanTime = (USHORT)(Slot->LastScanTime + 1);
}

static VOID PbtpDeleteSlotLocked(_Inout_ PBTP_SLOT* Slot)
{
    if (Slot->VhfHandle != NULL) {
        PbtpSubmitNeutralLocked(Slot);
        VhfDelete(Slot->VhfHandle, TRUE);
        Slot->VhfHandle = NULL;
    }
    Slot->State = PbtpSlotAbsent;
    Slot->Owner = NULL;
    Slot->InputMode = 3;
    Slot->FunctionSwitch = 0;
    Slot->NeedNeutral = 1;
    Slot->LastScanTime = 0;
}

static NTSTATUS PbtpAttachLocked(
    _Inout_ PBTP_CONTROL_CONTEXT* Control,
    _In_ WDFFILEOBJECT Owner,
    _Out_ PBTP_ATTACH_REPLY* Reply)
{
    PBTP_SLOT* slot = &Control->Slot;
    NTSTATUS status;
    HANDLE fileHandle = NULL;
    VHF_CONFIG config;

    RtlZeroMemory(Reply, sizeof(*Reply));

    if (slot->State == PbtpSlotReady) {
        if (slot->Owner == Owner) {
            Reply->State = PbtpSlotReady;
            Reply->Status = STATUS_SUCCESS;
            return STATUS_SUCCESS;
        }
        Reply->State = PbtpSlotFailed;
        Reply->Status = STATUS_DEVICE_BUSY;
        return STATUS_SUCCESS; /* IOCTL succeeded; reply carries busy status */
    }

    if (Control->IoTarget == NULL) {
        WDFIOTARGET ioTarget = NULL;
        WDF_IO_TARGET_OPEN_PARAMS openParams;

        status = WdfIoTargetCreate(Control->Device, WDF_NO_OBJECT_ATTRIBUTES, &ioTarget);
        if (!NT_SUCCESS(status)) goto Failed;

        WDF_IO_TARGET_OPEN_PARAMS_INIT_OPEN_BY_FILE(&openParams, NULL);
        status = WdfIoTargetOpen(ioTarget, &openParams);
        if (!NT_SUCCESS(status)) {
            WdfObjectDelete(ioTarget);
            goto Failed;
        }
        Control->IoTarget = ioTarget;
    }

    fileHandle = WdfIoTargetWdmGetTargetFileHandle(Control->IoTarget);
    if (fileHandle == NULL) {
        status = STATUS_DEVICE_NOT_READY;
        goto Failed;
    }

    RtlZeroMemory(slot, sizeof(*slot));
    VHF_CONFIG_INIT(&config, fileHandle, (USHORT)PBTP_REPORT_DESCRIPTOR_LENGTH, (PUCHAR)g_PtpReportDescriptor);
    config.VhfClientContext = slot;
    config.VendorID = PBTP_VENDOR_ID;
    config.ProductID = PBTP_PRODUCT_ID;
    config.VersionNumber = PBTP_VERSION_NUMBER;
    config.ContainerID = PbtpContainerId;
    config.EvtVhfAsyncOperationGetFeature = PbtpEvtGetFeature;
    config.EvtVhfAsyncOperationSetFeature = PbtpEvtSetFeature;

    status = VhfCreate(&config, &slot->VhfHandle);
    if (!NT_SUCCESS(status)) goto Failed;

    status = VhfStart(slot->VhfHandle);
    if (!NT_SUCCESS(status)) {
        VhfDelete(slot->VhfHandle, TRUE);
        slot->VhfHandle = NULL;
        goto Failed;
    }

    slot->State = PbtpSlotReady;
    slot->Owner = Owner;
    slot->InputMode = 3;
    slot->FunctionSwitch = 0;
    slot->NeedNeutral = 1;
    Reply->State = PbtpSlotReady;
    Reply->Status = STATUS_SUCCESS;
    return STATUS_SUCCESS;

Failed:
    slot->State = PbtpSlotFailed;
    slot->VhfHandle = NULL;
    slot->Owner = NULL;
    Reply->State = PbtpSlotFailed;
    Reply->Status = status;
    return STATUS_SUCCESS;
}

/* ---------------- VHF callbacks (do not acquire WdfWaitLock) ---------------- */

static ULONG PbtpPacketReportId(_In_ PHID_XFER_PACKET Pkt)
{
    if (Pkt->reportId != 0) return Pkt->reportId;
    if (Pkt->reportBuffer != NULL && Pkt->reportBufferLen > 0) return Pkt->reportBuffer[0];
    return 0;
}

static VOID PbtpEvtGetFeature(
    _In_ PVOID VhfClientContext,
    _In_ VHFOPERATIONHANDLE VhfOperationHandle,
    _In_opt_ PVOID VhfOperationContext,
    _In_ PHID_XFER_PACKET HidTransferPacket)
{
    PBTP_SLOT* slot = (PBTP_SLOT*)VhfClientContext;
    PUCHAR buf;
    ULONG len, rid;

    UNREFERENCED_PARAMETER(VhfOperationContext);
    if (VhfClientContext == NULL || HidTransferPacket == NULL ||
        HidTransferPacket->reportBuffer == NULL || HidTransferPacket->reportBufferLen == 0) {
        if (VhfOperationHandle != NULL)
            VhfAsyncOperationComplete(VhfOperationHandle, STATUS_INVALID_PARAMETER);
        return;
    }

    buf = HidTransferPacket->reportBuffer;
    len = HidTransferPacket->reportBufferLen;
    if (len > PBTP_MAX_FEATURE_REPORT_LEN) len = PBTP_MAX_FEATURE_REPORT_LEN;
    rid = PbtpPacketReportId(HidTransferPacket);

    if (rid == PBTP_REPORT_ID_MAX_COUNT) {
        if (len < 3) { VhfAsyncOperationComplete(VhfOperationHandle, STATUS_BUFFER_TOO_SMALL); return; }
        buf[0] = PBTP_REPORT_ID_MAX_COUNT; buf[1] = PBTP_MAX_CONTACTS; buf[2] = 0; /* pad type 0 */
    } else if (rid == PBTP_REPORT_ID_PTPHQA) {
        if (len < 257) { VhfAsyncOperationComplete(VhfOperationHandle, STATUS_BUFFER_TOO_SMALL); return; }
        buf[0] = PBTP_REPORT_ID_PTPHQA;
        RtlCopyMemory(buf + 1, g_PtpSampleCertBlob, 256);
    } else if (rid == PBTP_REPORT_ID_INPUT_MODE) {
        if (len < 2) { VhfAsyncOperationComplete(VhfOperationHandle, STATUS_BUFFER_TOO_SMALL); return; }
        buf[0] = PBTP_REPORT_ID_INPUT_MODE;
        buf[1] = (UCHAR)((slot != NULL && slot->InputMode == 0) ? 0 : 3);
    } else if (rid == PBTP_REPORT_ID_FUNCTION_SWITCH) {
        if (len < 2) { VhfAsyncOperationComplete(VhfOperationHandle, STATUS_BUFFER_TOO_SMALL); return; }
        buf[0] = PBTP_REPORT_ID_FUNCTION_SWITCH;
        buf[1] = (UCHAR)(slot != NULL ? slot->FunctionSwitch & 0x03 : 0);
    } else {
        VhfAsyncOperationComplete(VhfOperationHandle, STATUS_INVALID_DEVICE_REQUEST);
        return;
    }

    /* Zero any trailing bytes in VHF's transfer buffer (VhfUm sends its stored length). */
    {
        ULONG reportLen = 0;
        ULONG total = HidTransferPacket->reportBufferLen;
        if (total > PBTP_MAX_FEATURE_REPORT_LEN) total = PBTP_MAX_FEATURE_REPORT_LEN;
        switch (rid) {
        case PBTP_REPORT_ID_MAX_COUNT: reportLen = 3; break;
        case PBTP_REPORT_ID_PTPHQA: reportLen = 257; break;
        default: reportLen = 2; break;
        }
        if (total > reportLen) RtlZeroMemory(buf + reportLen, total - reportLen);
    }
    VhfAsyncOperationComplete(VhfOperationHandle, STATUS_SUCCESS);
}

static VOID PbtpEvtSetFeature(
    _In_ PVOID VhfClientContext,
    _In_ VHFOPERATIONHANDLE VhfOperationHandle,
    _In_opt_ PVOID VhfOperationContext,
    _In_ PHID_XFER_PACKET HidTransferPacket)
{
    PBTP_SLOT* slot = (PBTP_SLOT*)VhfClientContext;
    ULONG rid, len;
    UCHAR value = 0;
    PUCHAR buf;

    UNREFERENCED_PARAMETER(VhfOperationContext);
    if (slot == NULL || HidTransferPacket == NULL) {
        VhfAsyncOperationComplete(VhfOperationHandle, STATUS_INVALID_PARAMETER);
        return;
    }

    rid = PbtpPacketReportId(HidTransferPacket);
    buf = HidTransferPacket->reportBuffer;
    len = HidTransferPacket->reportBufferLen;
    if (buf != NULL && len > 0) {
        if (len >= 2 && buf[0] == rid) value = buf[1];
        else value = buf[0];
    }

    if (rid == PBTP_REPORT_ID_INPUT_MODE) {
        slot->InputMode = (value == 3) ? 3u : 0u;
        InterlockedExchange(&slot->NeedNeutral, 1);
    } else if (rid == PBTP_REPORT_ID_FUNCTION_SWITCH) {
        slot->FunctionSwitch = (value & 0x03u);
    } else {
        VhfAsyncOperationComplete(VhfOperationHandle, STATUS_INVALID_DEVICE_REQUEST);
        return;
    }

    VhfAsyncOperationComplete(VhfOperationHandle, STATUS_SUCCESS);
}

/* ---------------- WDF / IOCTL entry points ---------------- */

NTSTATUS DriverEntry(_In_ PDRIVER_OBJECT DriverObject, _In_ PUNICODE_STRING RegistryPath)
{
    WDF_DRIVER_CONFIG config;
    WDF_DRIVER_CONFIG_INIT(&config, PbtpEvtDriverDeviceAdd);
    config.DriverPoolTag = PBTP_POOL_TAG;
    return WdfDriverCreate(DriverObject, RegistryPath, WDF_NO_OBJECT_ATTRIBUTES, &config, WDF_NO_HANDLE);
}

NTSTATUS PbtpEvtDriverDeviceAdd(_In_ WDFDRIVER Driver, _Inout_ PWDFDEVICE_INIT DeviceInit)
{
    WDFDEVICE device;
    WDF_OBJECT_ATTRIBUTES attributes;
    WDF_FILEOBJECT_CONFIG fileConfig;
    WDF_IO_QUEUE_CONFIG queueConfig;
    WDFQUEUE queue;
    PBTP_CONTROL_CONTEXT* control;
    NTSTATUS status;

    UNREFERENCED_PARAMETER(Driver);

    /* vhf (installed by hidvhf.inf as function driver in VhfMode=2) owns power policy. */
    WdfDeviceInitSetPowerPolicyOwnership(DeviceInit, FALSE);

    WDF_FILEOBJECT_CONFIG_INIT(&fileConfig, NULL, NULL, PbtpEvtFileCleanup);
    WdfDeviceInitSetFileObjectConfig(DeviceInit, &fileConfig, WDF_NO_OBJECT_ATTRIBUTES);

    WDF_OBJECT_ATTRIBUTES_INIT_CONTEXT_TYPE(&attributes, PBTP_CONTROL_CONTEXT);
    attributes.EvtCleanupCallback = PbtpEvtDeviceCleanup;

    status = WdfDeviceCreate(&DeviceInit, &attributes, &device);
    if (!NT_SUCCESS(status)) return status;

    control = PbtpGetControlContext(device);
    RtlZeroMemory(control, sizeof(*control));
    control->Device = device;
    control->Slot.State = PbtpSlotAbsent;
    control->Slot.InputMode = 3;

    status = WdfWaitLockCreate(WDF_NO_OBJECT_ATTRIBUTES, &control->Lock);
    if (!NT_SUCCESS(status)) return status;

    WDF_IO_QUEUE_CONFIG_INIT_DEFAULT_QUEUE(&queueConfig, WdfIoQueueDispatchSequential);
    queueConfig.EvtIoDeviceControl = PbtpEvtIoDeviceControl;
    status = WdfIoQueueCreate(device, &queueConfig, WDF_NO_OBJECT_ATTRIBUTES, &queue);
    if (!NT_SUCCESS(status)) return status;

    return WdfDeviceCreateDeviceInterface(device, &GUID_DEVINTERFACE_PHONEBRIDGE_TP, NULL);
}

VOID PbtpEvtIoDeviceControl(
    _In_ WDFQUEUE Queue,
    _In_ WDFREQUEST Request,
    _In_ size_t OutputBufferLength,
    _In_ size_t InputBufferLength,
    _In_ ULONG IoControlCode)
{
    PBTP_CONTROL_CONTEXT* control = PbtpGetControlContext(WdfIoQueueGetDevice(Queue));
    WDFFILEOBJECT owner = WdfRequestGetFileObject(Request);
    NTSTATUS status = STATUS_INVALID_DEVICE_REQUEST;
    size_t written = 0;
    PVOID input = NULL, output = NULL;

    if (owner == NULL) {
        WdfRequestComplete(Request, STATUS_INVALID_DEVICE_REQUEST);
        return;
    }

    WdfWaitLockAcquire(control->Lock, NULL);

    switch (IoControlCode) {
    case IOCTL_PBTP_GET_INFO:
        if (OutputBufferLength == sizeof(PBTP_INFO_REPLY) &&
            NT_SUCCESS(WdfRequestRetrieveOutputBuffer(Request, sizeof(PBTP_INFO_REPLY), &output, NULL))) {
            PBTP_INFO_REPLY* reply = (PBTP_INFO_REPLY*)output;
            reply->ProtocolVersion = PBTP_PROTOCOL_VERSION;
            reply->DriverVersion = PBTP_DRIVER_VERSION;
            reply->State = control->Slot.State;
            reply->InputMode = control->Slot.InputMode;
            written = sizeof(*reply);
            status = STATUS_SUCCESS;
        }
        break;

    case IOCTL_PBTP_ATTACH:
        if (InputBufferLength == 0 && OutputBufferLength == sizeof(PBTP_ATTACH_REPLY) &&
            NT_SUCCESS(WdfRequestRetrieveOutputBuffer(Request, sizeof(PBTP_ATTACH_REPLY), &output, NULL))) {
            status = PbtpAttachLocked(control, owner, (PBTP_ATTACH_REPLY*)output);
            if (NT_SUCCESS(status)) written = sizeof(PBTP_ATTACH_REPLY);
        }
        break;

    case IOCTL_PBTP_SUBMIT:
        if (InputBufferLength == sizeof(PBTP_SUBMIT_REQUEST) &&
            NT_SUCCESS(WdfRequestRetrieveInputBuffer(Request, sizeof(PBTP_SUBMIT_REQUEST), &input, NULL))) {
            const PBTP_SUBMIT_REQUEST* req = (const PBTP_SUBMIT_REQUEST*)input;
            PBTP_SLOT* slot = &control->Slot;
            if (slot->State != PbtpSlotReady) {
                status = STATUS_DEVICE_NOT_READY;
            } else if (slot->Owner != owner) {
                status = STATUS_ACCESS_DENIED;
            } else if (req->ProtocolVersion != PBTP_PROTOCOL_VERSION ||
                       req->ReportLength != PBTP_INPUT_REPORT_LEN ||
                       req->Report[0] != PBTP_REPORT_ID_TOUCHPAD ||
                       req->Report[33] > PBTP_MAX_CONTACTS) {
                status = STATUS_INVALID_PARAMETER;
            } else {
                if (InterlockedExchange(&slot->NeedNeutral, 0) != 0) {
                    PbtpSubmitNeutralLocked(slot);
                }
                if (slot->InputMode == 3) {
                    HID_XFER_PACKET packet;
                    /* Ensure consecutive Scan Time never repeats. */
                    USHORT scan = (USHORT)(req->Report[31] | ((USHORT)req->Report[32] << 8));
                    if (scan == slot->LastScanTime) scan = (USHORT)(scan + 1);
                    slot->LastScanTime = scan;

                    /* Copy into a local writable buffer so scan time adjustment is clean. */
                    {
                        UINT8 report[PBTP_INPUT_REPORT_LEN];
                        RtlCopyMemory(report, req->Report, sizeof(report));
                        report[31] = (UCHAR)(scan & 0xff);
                        report[32] = (UCHAR)(scan >> 8);
                        RtlZeroMemory(&packet, sizeof(packet));
                        packet.reportId = PBTP_REPORT_ID_TOUCHPAD;
                        packet.reportBuffer = report;
                        packet.reportBufferLen = sizeof(report);
                        status = VhfReadReportSubmit(slot->VhfHandle, &packet);
                    }
                } else {
                    status = STATUS_SUCCESS; /* host selected mouse collection; do not emit PTP */
                }
            }
        }
        break;

    case IOCTL_PBTP_RELEASE:
        if (InputBufferLength == 0) {
            if (control->Slot.State != PbtpSlotReady) status = STATUS_DEVICE_NOT_READY;
            else if (control->Slot.Owner != owner) status = STATUS_ACCESS_DENIED;
            else { PbtpSubmitNeutralLocked(&control->Slot); status = STATUS_SUCCESS; }
        }
        break;

    case IOCTL_PBTP_DETACH:
        if (InputBufferLength == 0) {
            if (control->Slot.State == PbtpSlotAbsent) status = STATUS_SUCCESS;
            else if (control->Slot.Owner != owner) status = STATUS_ACCESS_DENIED;
            else { PbtpDeleteSlotLocked(&control->Slot); status = STATUS_SUCCESS; }
        }
        break;

    default:
        break;
    }

    WdfWaitLockRelease(control->Lock);
    WdfRequestCompleteWithInformation(Request, status, written);
}

VOID PbtpEvtFileCleanup(_In_ WDFFILEOBJECT FileObject)
{
    PBTP_CONTROL_CONTEXT* control = PbtpGetControlContext(WdfFileObjectGetDevice(FileObject));
    WdfWaitLockAcquire(control->Lock, NULL);
    if (control->Slot.Owner == FileObject && control->Slot.State != PbtpSlotAbsent) {
        PbtpDeleteSlotLocked(&control->Slot);
    }
    WdfWaitLockRelease(control->Lock);
}

VOID PbtpEvtDeviceCleanup(_In_ WDFOBJECT Object)
{
    PBTP_CONTROL_CONTEXT* control = PbtpGetControlContext((WDFDEVICE)Object);
    PbtpDeleteSlotLocked(&control->Slot);
    if (control->IoTarget != NULL) {
        WdfObjectDelete(control->IoTarget);
        control->IoTarget = NULL;
    }
}
