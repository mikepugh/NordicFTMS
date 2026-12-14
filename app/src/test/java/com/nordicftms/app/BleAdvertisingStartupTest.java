package com.nordicftms.app;

import android.bluetooth.le.AdvertiseCallback;

import com.nordicftms.app.BleAdvertisingStartup.NameResult;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class BleAdvertisingStartupTest {
    private String adapterName = "Console";
    private final BleAdvertisingStartup.NameWriter unexpectedRename = name -> {
        fail("Unexpected rename request");
        return false;
    };

    @Test
    public void alreadyNamedAdapterDoesNotNeedRenamePermission() {
        assertEquals(NameResult.READY, BleAdvertisingStartup.prepareName(
                () -> "NordicFTMS", unexpectedRename, false));
    }

    @Test
    public void normalRenameUsesTheConfirmedName() {
        assertEquals(NameResult.READY, BleAdvertisingStartup.prepareName(
                () -> adapterName, name -> {
                    adapterName = name;
                    return true;
                }, false));
        assertEquals("NordicFTMS", adapterName);
    }

    @Test
    public void refusedRenameAllowsUnnamedAdvertising() {
        assertEquals(NameResult.REJECTED, BleAdvertisingStartup.prepareName(
                () -> "A private name too long for a BLE packet", name -> false, false));
        assertEquals(NameResult.WRITE_FAILED, BleAdvertisingStartup.prepareName(
                () -> adapterName, name -> { throw new SecurityException(); }, false));
        assertEquals(NameResult.READ_FAILED, BleAdvertisingStartup.prepareName(
                () -> { throw new IllegalStateException(); }, unexpectedRename, false));
    }

    @Test
    public void delayedRenameWaitsOnceAndNeverPublishesAnUnconfirmedName() {
        assertEquals(NameResult.PENDING, BleAdvertisingStartup.prepareName(
                () -> adapterName, name -> true, false));
        assertEquals(NameResult.UNCONFIRMED, BleAdvertisingStartup.prepareName(
                () -> adapterName, unexpectedRename, true));
        assertEquals(NameResult.UNCONFIRMED, BleAdvertisingStartup.prepareName(
                () -> null, unexpectedRename, true));
        assertEquals(NameResult.READY, BleAdvertisingStartup.prepareName(
                () -> "NordicFTMS", unexpectedRename, true));
    }

    @Test
    public void advertiserLookupRetriesAreBounded() {
        assertEquals(1000L, BleAdvertisingStartup.advertiserRetryDelayMs(0));
        assertEquals(2000L, BleAdvertisingStartup.advertiserRetryDelayMs(1));
        assertEquals(0L, BleAdvertisingStartup.advertiserRetryDelayMs(2));
        assertEquals(0L, BleAdvertisingStartup.advertiserRetryDelayMs(3));
    }

    @Test
    public void onlyAnOversizedNamedPacketGetsOneNamelessRetry() {
        int tooLarge = AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE;
        assertTrue(BleAdvertisingStartup.retryWithoutName(true, tooLarge));
        assertFalse(BleAdvertisingStartup.retryWithoutName(false, tooLarge));
        assertFalse(BleAdvertisingStartup.retryWithoutName(true,
                AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED));
        assertFalse(BleAdvertisingStartup.retryWithoutName(true,
                AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS));
    }

    @Test
    public void unsupportedFeatureIsDistinctFromBusyAdvertiserAndUnknownCodes() {
        assertTrue(BleAdvertisingStartup.describeFailure(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED)
                .contains("does not support"));
        assertTrue(BleAdvertisingStartup.describeFailure(AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS)
                .contains("busy"));
        assertTrue(BleAdvertisingStartup.describeFailure(99).contains("code 99"));
    }

    @Test
    public void summaryKeepsRenameRefusalEvenWhenAdvertisingSucceeds() {
        BleAdvertisingStartup startup = new BleAdvertisingStartup();
        startup.gattReady(true);
        startup.advertiserLookup(1, false);
        startup.advertiserLookup(2, true);
        startup.nameResult(BleAdvertisingStartup.prepareName(() -> "Private console name", name -> false, false));
        startup.outcome("started without name");
        assertEquals("GATT ready (FTMS + RSC) · advertiser available on try 2 · rename rejected · started without name",
                startup.summary());
        assertFalse(startup.summary().contains("Private console name"));
    }

    @Test
    public void lookupFailureDoesNotSuggestThatANameOrPacketWasSent() {
        BleAdvertisingStartup startup = new BleAdvertisingStartup();
        startup.gattReady(false);
        startup.advertiserLookup(3, false);
        startup.outcome("advertiser_unavailable");
        assertEquals("GATT ready (FTMS) · advertiser unavailable on try 3 · advertiser_unavailable",
                startup.summary());
    }

    @Test
    public void packetRetryPreservesBothCallbackCodes() {
        BleAdvertisingStartup startup = new BleAdvertisingStartup();
        startup.gattReady(true);
        startup.advertiserLookup(1, true);
        startup.nameResult(NameResult.READY);
        startup.retryOversizedPacket();
        startup.outcome(BleAdvertisingStartup.describeFailure(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR));
        assertTrue(startup.summary().contains("code 1"));
        assertTrue(startup.summary().contains("code 4"));
    }
}
