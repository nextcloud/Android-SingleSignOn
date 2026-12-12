/*
 * Nextcloud Android SingleSignOn Library
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.android.sso.api;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;

import com.nextcloud.android.sso.aidl.NextcloudRequest;
import com.nextcloud.android.sso.helper.ExponentialBackoff;
import com.nextcloud.android.sso.model.SingleSignOnAccount;

import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class AidlNetworkRequestTest {

    private static final String ACCOUNT_TYPE = "nextcloud";

    private Context context;
    private NextcloudAPI.ApiConnectedListener callback;
    private SingleSignOnAccount account;
    private AidlNetworkRequest request;

    @Before
    public void setUp() {
        context = mock(Context.class);
        callback = mock(NextcloudAPI.ApiConnectedListener.class);
        account = new SingleSignOnAccount("name", "userId", "token", "https://example.com", ACCOUNT_TYPE);
        request = new AidlNetworkRequest(context, account, callback);
    }

    private ServiceConnection connectAndCaptureServiceConnection() {
        when(context.bindService(any(Intent.class), any(ServiceConnection.class), anyInt())).thenReturn(true);
        request.connect(ACCOUNT_TYPE);

        final var connectionCaptor = ArgumentCaptor.forClass(ServiceConnection.class);
        verify(context).bindService(any(Intent.class), connectionCaptor.capture(), anyInt());
        return connectionCaptor.getValue();
    }

    @Test
    public void onServiceConnectedBeforeCloseInvokesCallback() {
        final var connection = connectAndCaptureServiceConnection();

        connection.onServiceConnected(new ComponentName("com.nextcloud.client", "AccountManagerService"), mock(IBinder.class));

        verify(callback).onConnected();
    }

    @Test
    public void onServiceConnectedAfterCloseDoesNotThrowAndDoesNotInvokeCallback() {
        final var connection = connectAndCaptureServiceConnection();

        request.close();
        connection.onServiceConnected(new ComponentName("com.nextcloud.client", "AccountManagerService"), mock(IBinder.class));

        verify(callback, never()).onConnected();
    }

    @Test
    public void closeBeforeServiceConnectedUnbindsServiceConnection() {
        final var connection = connectAndCaptureServiceConnection();

        request.close();

        verify(context).unbindService(connection);
    }

    @Test
    public void closeWhileBindServiceInFlightUnbindsImmediately() {
        final var capturedConnection = new AtomicReference<ServiceConnection>();
        doAnswer(invocation -> {
            capturedConnection.set(invocation.getArgument(1));
            request.close();
            return true;
        }).when(context).bindService(any(Intent.class), any(ServiceConnection.class), anyInt());

        request.connect(ACCOUNT_TYPE);

        verify(context).unbindService(capturedConnection.get());
    }

    @Test
    public void connectSecurityExceptionAfterCloseDoesNotThrowAndDoesNotInvokeCallback() {
        doAnswer(invocation -> {
            request.close();
            throw new SecurityException("permission denied");
        }).when(context).bindService(any(Intent.class), any(ServiceConnection.class), anyInt());

        request.connect(ACCOUNT_TYPE);

        verify(callback, never()).onError(any(Exception.class));
    }

    @Test
    public void closeToleratesUnregisteredServiceException() {
        final var connection = connectAndCaptureServiceConnection();
        doThrow(new IllegalArgumentException("Service not registered")).when(context).unbindService(connection);

        request.close();

        verify(context).unbindService(connection);
    }

    @Test
    public void closeCancelsPendingBackoffAndPreventsConnectAfterClose() {
        final var scheduledRunnable = new AtomicReference<Runnable>();
        final var removed = new AtomicReference<>(false);
        final var requestWithFakeBackoff = new AidlNetworkRequest(context, account, callback) {
            @Override
            ExponentialBackoff createBackoff(String accountType) {
                final var backoff = super.createBackoff(accountType);
                backoff.setHandlerAdapter(new ExponentialBackoff.HandlerAdapter() {
                    @Override
                    public boolean postDelayed(Runnable runnable, long delayMillis) {
                        scheduledRunnable.set(runnable);
                        return true;
                    }

                    @Override
                    public void removeCallbacks(Runnable runnable) {
                        if (runnable.equals(scheduledRunnable.get())) {
                            removed.set(true);
                        }
                    }
                });
                return backoff;
            }
        };

        requestWithFakeBackoff.connectApiWithBackoff();
        requestWithFakeBackoff.close();

        assertTrue(removed.get());
        scheduledRunnable.get().run();
        verify(context, never()).bindService(any(Intent.class), any(ServiceConnection.class), anyInt());
    }

    @Test
    public void performNetworkRequestAfterCloseThrowsIllegalStateException() {
        request.close();

        final var ncRequest = new NextcloudRequest.Builder()
            .setMethod("GET")
            .setUrl("/ocs/v2.php/cloud/capabilities")
            .build();

        assertThrows(IllegalStateException.class, () -> request.performNetworkRequestV2(ncRequest, null));
        assertThrows(IllegalStateException.class, () -> request.getAccountName());
        assertThrows(IllegalStateException.class, () -> request.getAccountToken());
    }

    @Test
    public void closeWakesWaitingThreadWithIllegalStateException() throws InterruptedException {
        final var error = new AtomicReference<Throwable>();
        final var finished = new CountDownLatch(1);

        final var waiter = new Thread(() -> {
            try {
                request.waitForApi();
            } catch (Throwable t) {
                error.set(t);
            } finally {
                finished.countDown();
            }
        });
        waiter.start();

        // Give the waiter thread a moment to enter waitForApi(), then close
        Thread.sleep(100);
        request.close();

        assertTrue("waitForApi() should wake up promptly on close()", finished.await(2, TimeUnit.SECONDS));
        assertTrue("Expected IllegalStateException, got: " + error.get(), error.get() instanceof IllegalStateException);
    }
}
