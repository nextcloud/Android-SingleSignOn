/*
 * Nextcloud Android SingleSignOn Library
 *
 * SPDX-FileCopyrightText: 2018-2024 Nextcloud GmbH and Nextcloud contributors
 * SPDX-FileCopyrightText: 2021-2023 Stefan Niedermann <info@niedermann.it>
 * SPDX-FileCopyrightText: 2018-2020 David Luhmer <david-dev@live.de>
 * SPDX-FileCopyrightText: 2019 Tobias Kaminsky <tobias@kaminsky.me>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.android.sso.api;

import android.content.Context;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import com.nextcloud.android.sso.aidl.NextcloudRequest;
import com.nextcloud.android.sso.helper.ExponentialBackoff;
import com.nextcloud.android.sso.model.SingleSignOnAccount;

import java.io.InputStream;

public abstract class NetworkRequest implements AutoCloseable {

    private static final String TAG = NetworkRequest.class.getCanonicalName();
    protected static final String DESTROYED_ERROR_MESSAGE =
        "API already destroyed! You cannot reuse a stopped API instance";

    private volatile SingleSignOnAccount mAccount;
    private final Object mBackoffLock = new Object();
    private ExponentialBackoff mBackoff;
    protected volatile Context mContext;
    protected volatile NextcloudAPI.ApiConnectedListener mCallback;
    protected volatile boolean mDestroyed = false; // Flag indicating if API is destroyed

    protected NetworkRequest(@NonNull Context context, @NonNull SingleSignOnAccount account, @NonNull NextcloudAPI.ApiConnectedListener callback) {
        this.mContext = context;
        this.mAccount = account;
        this.mCallback = callback;
    }

    protected void ensureNotDestroyed() {
        if (mDestroyed) {
            throw new IllegalStateException(DESTROYED_ERROR_MESSAGE);
        }
    }

    protected void connect(String type) {
        Log.d(TAG, "[connect] connect() called [" + Thread.currentThread().getName() + "] Account-Type: [" + type + "]");
        ensureNotDestroyed();
    }

    protected abstract Response performNetworkRequestV2(NextcloudRequest request, InputStream requestBodyInputStream) throws Exception;

    protected void connectApiWithBackoff() {
        Log.d(TAG, "[connectApiWithBackoff] connectApiWithBackoff() called from Thread: [" + Thread.currentThread().getName() + "]");
        final SingleSignOnAccount account = mAccount;
        if (mDestroyed || account == null) {
            Log.w(TAG, "[connectApiWithBackoff] API already destroyed - skipping connect");
            return;
        }
        final ExponentialBackoff backoff = createBackoff(account.type);
        final ExponentialBackoff previousBackoff;
        synchronized (mBackoffLock) {
            if (mDestroyed) {
                backoff.close();
                return;
            }
            previousBackoff = mBackoff;
            mBackoff = backoff;
        }
        if (previousBackoff != null) {
            previousBackoff.close();
        }
        backoff.start();
    }

    @VisibleForTesting
    ExponentialBackoff createBackoff(@NonNull String accountType) {
        return new ExponentialBackoff(1_000, 5_000, 2, 5, Looper.getMainLooper(), () -> {
            if (mDestroyed) {
                Log.w(TAG, "[connectApiWithBackoff] API already destroyed - skipping retry");
                return;
            }
            Log.d(TAG, "[connectApiWithBackoff] trying to connect..");
            connect(accountType);
        }, () -> {
            Log.e(TAG, "Unable to recover API");
            close();
        });
    }

    @Override
    public void close() {
        mDestroyed = true;
        mCallback = null;
        mAccount = null;
        final ExponentialBackoff backoff;
        synchronized (mBackoffLock) {
            backoff = mBackoff;
            mBackoff = null;
        }
        if (backoff != null) {
            backoff.close();
        }
    }

    protected String getAccountName() {
        final SingleSignOnAccount account = mAccount;
        if (mDestroyed || account == null) {
            throw new IllegalStateException(DESTROYED_ERROR_MESSAGE);
        }
        return account.name;
    }

    protected String getAccountToken() {
        final SingleSignOnAccount account = mAccount;
        if (mDestroyed || account == null) {
            throw new IllegalStateException(DESTROYED_ERROR_MESSAGE);
        }
        return account.token;
    }

}
