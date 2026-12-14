package com.nordicftms.app;

import android.bluetooth.le.AdvertiseCallback;

/** Decisions for one GATT generation, before Android starts advertising. */
final class BleAdvertisingStartup {
    static final String DEVICE_NAME = "NordicFTMS";
    static final long NAME_SETTLE_MS = 500L;

    enum NameResult {
        READY("name confirmed"),
        PENDING("waiting for rename"),
        REJECTED("rename rejected"),
        READ_FAILED("name read failed"),
        WRITE_FAILED("rename threw an exception"),
        UNCONFIRMED("rename unconfirmed");

        final String description;

        NameResult(String description) {
            this.description = description;
        }
    }

    interface NameReader {
        String getName();
    }

    interface NameWriter {
        boolean setName(String name);
    }

    // Keep only the current attempt. Labels never contain the adapter name or address.
    private String gatt = "";
    private String advertiser = "";
    private String name = "";
    private String outcome = "";

    void gattReady(boolean includesRsc) {
        gatt = includesRsc ? "GATT ready (FTMS + RSC)" : "GATT ready (FTMS)";
    }

    void advertiserLookup(int attempt, boolean available) {
        advertiser = " · advertiser " + (available ? "available" : "unavailable") + " on try " + attempt;
    }

    void nameResult(NameResult result) {
        name = " · " + result.description;
    }

    void retryOversizedPacket() {
        name = " · named packet too large (code 1)";
    }

    void outcome(String result) {
        outcome = " · " + result;
    }

    String summary() {
        return (gatt.isEmpty() ? "GATT setup" : gatt) + advertiser + name + outcome;
    }

    static long advertiserRetryDelayMs(int retries) {
        if (retries == 0) return 1000L;
        if (retries == 1) return 2000L;
        return 0L;
    }

    // Android uses the adapter's current name in the packet. Never include a
    // different (possibly personal or oversized) name if a rename fails or lags.
    static NameResult prepareName(NameReader reader, NameWriter writer, boolean alreadyRequested) {
        try {
            if (DEVICE_NAME.equals(reader.getName())) return NameResult.READY;
            if (alreadyRequested) return NameResult.UNCONFIRMED;
            try {
                if (!writer.setName(DEVICE_NAME)) return NameResult.REJECTED;
            } catch (RuntimeException unavailable) {
                // Some consoles restrict changing the system name independently of advertising.
                return NameResult.WRITE_FAILED;
            }
            return DEVICE_NAME.equals(reader.getName()) ? NameResult.READY : NameResult.PENDING;
        } catch (RuntimeException unavailable) {
            return NameResult.READ_FAILED;
        }
    }

    static boolean retryWithoutName(boolean includedName, int code) {
        return includedName && code == AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE;
    }

    static String describeFailure(int code) {
        String reason;
        switch (code) {
            case AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE:
                reason = "the advertising packet is too large";
                break;
            case AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS:
                reason = "all Bluetooth advertising slots are busy";
                break;
            case AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED:
                reason = "advertising is already running for this request";
                break;
            case AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR:
                reason = "the Android Bluetooth service reported an internal error";
                break;
            case AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED:
                reason = "Android reports that this console does not support BLE advertising";
                break;
            default:
                reason = "Android returned an unknown error";
        }
        return "BLE advertising failed (code " + code + ") because " + reason + ".";
    }
}
