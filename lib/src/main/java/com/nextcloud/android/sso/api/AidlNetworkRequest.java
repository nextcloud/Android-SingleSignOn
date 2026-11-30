/*
 * Nextcloud Android SingleSignOn Library
 *
 * SPDX-FileCopyrightText: 2018-2024 Nextcloud GmbH and Nextcloud contributors
 * SPDX-FileCopyrightText: 2021-2023 Stefan Niedermann <info@niedermann.it>
 * SPDX-FileCopyrightText: 2019 Tobias Kaminsky <tobias@kaminsky.me>
 * SPDX-FileCopyrightText: 2019-2020 David Luhmer <david-dev@live.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.android.sso.api;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Looper;
import android.os.NetworkOnMainThreadException;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import com.google.gson.Gson;
import com.nextcloud.android.sso.FilesAppTypeRegistry;
import com.nextcloud.android.sso.aidl.IInputStreamService;
import com.nextcloud.android.sso.aidl.NextcloudRequest;
import com.nextcloud.android.sso.exceptions.NextcloudApiNotRespondingException;
import com.nextcloud.android.sso.model.SingleSignOnAccount;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import static com.nextcloud.android.sso.aidl.ParcelFileDescriptorUtil.pipeFrom;
import static com.nextcloud.android.sso.exceptions.SSOException.parseNextcloudCustomException;

public class AidlNetworkRequest extends NetworkRequest {
    private static final String TAG = AidlNetworkRequest.class.getCanonicalName();

    private final Object mStateLock = new Object();
    private volatile IInputStreamService mService = null;
    private final AtomicBoolean mBound = new AtomicBoolean(false); // Flag indicating whether the service connection has been established
    private final AtomicBoolean mBindingRequested = new AtomicBoolean(false); // Flag indicating whether we have called bind on the service

    AidlNetworkRequest(@NonNull Context context, @NonNull SingleSignOnAccount account, @NonNull NextcloudAPI.ApiConnectedListener callback) {
        super(context, account, callback);
    }

    /**
     * Class for interacting with the main interface of the service.
     */
    private final ServiceConnection mConnection = new ServiceConnection() {
        public void onServiceConnected(ComponentName className, IBinder service) {
            Log.d(TAG, "[onServiceConnected] called from Thread: [" + Thread.currentThread().getName() + "] with IBinder [" + className + "]: " + service);

            final NextcloudAPI.ApiConnectedListener callback;
            synchronized (mStateLock) {
                callback = mCallback;
                if (mDestroyed || callback == null) {
                    // API has been closed while the connection was still being established
                    Log.w(TAG, "[onServiceConnected] API already closed - ignoring connection to [" + className + "]");
                    return;
                }

                mService = IInputStreamService.Stub.asInterface(service);
                mBound.set(true);
                mStateLock.notifyAll();
            }
            callback.onConnected();
        }

        public void onServiceDisconnected(ComponentName className) {
            Log.w(TAG, "[onServiceDisconnected] [" + className + "]");
            // This is called when the connection with the service has been
            // unexpectedly disconnected -- that is, its process crashed or the service was
            // terminated due to an update (e.g. google play store)

            final boolean shouldReconnect;
            synchronized (mStateLock) {
                mService = null;
                mBound.set(false);
                shouldReconnect = !mDestroyed;
            }
            if (shouldReconnect) {
                // In case we're currently not reconnecting
                Log.d(TAG, "[onServiceDisconnected] Reconnecting lost service connection to component: [" + className + "]");
                reconnect();
            }
        }
    };

    public void connect(String type) {
        Log.d(TAG, "[connect] Binding to AccountManagerService for type [" + type + "]");
        final Context context;
        synchronized (mStateLock) {
            super.connect(type);
            context = mContext;
            if (context == null) {
                throw new IllegalStateException(DESTROYED_ERROR_MESSAGE);
            }
        }

        final String componentName = FilesAppTypeRegistry.getInstance().findByAccountType(type).packageId();

        Log.d(TAG, "[connect] Component name is: [" + componentName + "]");

        try {
            final Intent intentService = new Intent();
            intentService.setComponent(new ComponentName(componentName,
                "com.owncloud.android.services.AccountManagerService"));
            // https://developer.android.com/reference/android/content/Context#BIND_ABOVE_CLIENT
            if (!context.bindService(intentService, mConnection, Context.BIND_AUTO_CREATE | Context.BIND_ABOVE_CLIENT)) {
                Log.d(TAG, "[connect] Binding to AccountManagerService returned false");
                throw new IllegalStateException("Binding to AccountManagerService returned false");
            } else {
                Log.d(TAG, "[connect] Bound to AccountManagerService successfully");
                final boolean unbindImmediately;
                synchronized (mStateLock) {
                    if (mDestroyed) {
                        unbindImmediately = true;
                    } else {
                        mBindingRequested.set(true);
                        unbindImmediately = false;
                    }
                }
                if (unbindImmediately) {
                    safeUnbindService(context);
                }
            }
        } catch (SecurityException e) {
            Log.e(TAG, "[connect] can't bind to AccountManagerService, check permission in Manifest");
            final NextcloudAPI.ApiConnectedListener callback = mCallback;
            if (!mDestroyed && callback != null) {
                callback.onError(e);
            }
        }
    }

    public void reconnect() {
        Log.d(TAG, "[reconnect] called");
        unbindService();
        connectApiWithBackoff();
    }

    @Override
    public void close() {
        final Context contextToUnbind;
        synchronized (mStateLock) {
            super.close();
            if (mBindingRequested.getAndSet(false)) {
                contextToUnbind = mContext;
                if (contextToUnbind == null) {
                    Log.e(TAG, "[unbindService] Context was null, cannot unbind nextcloud single sign-on service connection!");
                }
            } else {
                contextToUnbind = null;
            }
            mContext = null;
            mBound.set(false);
            mService = null;
            mStateLock.notifyAll();
        }
        if (contextToUnbind != null) {
            safeUnbindService(contextToUnbind);
        }
    }

    private void unbindService() {
        // Unbind whenever a binding has been requested: the ServiceConnection stays registered
        // even if the connection has not been established yet and would otherwise still receive
        // onServiceConnected() after this API has been closed
        final Context contextToUnbind;
        synchronized (mStateLock) {
            if (mBindingRequested.getAndSet(false)) {
                contextToUnbind = mContext;
                if (contextToUnbind == null) {
                    Log.e(TAG, "[unbindService] Context was null, cannot unbind nextcloud single sign-on service connection!");
                }
            } else {
                contextToUnbind = null;
            }
            mBound.set(false);
            mService = null;
        }
        if (contextToUnbind != null) {
            safeUnbindService(contextToUnbind);
        }
    }

    private void safeUnbindService(@NonNull Context context) {
        try {
            Log.d(TAG, "[unbindService] Unbinding AccountManagerService");
            context.unbindService(mConnection);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "[unbindService] Service was not registered or already unbound: " + e.getMessage());
        }
    }

    @VisibleForTesting
    IInputStreamService waitForApi() throws NextcloudApiNotRespondingException {
        synchronized (mStateLock) {
            ensureNotDestroyed();
            // If service is not bound yet.. wait
            final long deadlineMs = System.currentTimeMillis() + 10_000L;
            while (!mDestroyed && (!mBound.get() || mService == null)) {
                final long remainingMs = deadlineMs - System.currentTimeMillis();
                if (remainingMs <= 0) {
                    break;
                }
                Log.v(TAG, "[waitForApi] - api not ready yet.. waiting [" + Thread.currentThread().getName() + "]");
                try {
                    mStateLock.wait(remainingMs);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    Log.e(TAG, "WaitForAPI failed", ex);
                    break;
                }
            }

            ensureNotDestroyed();

            // If api is still not bound after 10 seconds.. try reconnecting
            if (!mBound.get() || mService == null) {
                final Context context = mContext;
                if (context == null) {
                    throw new IllegalStateException(DESTROYED_ERROR_MESSAGE);
                }
                throw new NextcloudApiNotRespondingException(context);
            }
            return mService;
        }
    }

    /**
     * The InputStreams needs to be closed after reading from it
     *
     * @param request {@link NextcloudRequest} request to be executed on server via Files app
     * @param requestBodyInputStream inputstream to be sent to the server
     * @return InputStream answer from server as InputStream
     * @throws Exception or SSOException
     */
    public Response performNetworkRequestV2(NextcloudRequest request, InputStream requestBodyInputStream) throws Exception {
        ensureNotDestroyed();
        final ParcelFileDescriptor output = performAidlNetworkRequestV2(request, requestBodyInputStream);
        final InputStream os = new ParcelFileDescriptor.AutoCloseInputStream(output);
        try {
            final var response = deserializeObjectV2(os);

            // Handle Remote Exceptions
            final Exception remoteException = response.exception();
            if (remoteException != null) {
                if (remoteException.getMessage() != null) {
                    final Context context = mContext;
                    if (context != null) {
                        throw parseNextcloudCustomException(context, remoteException);
                    }
                }
                throw remoteException;
            }
            // os stream needs to stay open to be able to read response
            return new Response(os, response.headers);
        } catch (Exception e) {
            // close os stream if something goes wrong and no response will be created
            os.close();
            throw e;
        }
    }

    /**
     * <strong>DO NOT CALL THIS METHOD DIRECTLY</strong> - use {@link #performNetworkRequestV2} instead
     *
     * @param request, requestBodyInputStream
     * @throws IOException, RemoteException, NextcloudApiNotRespondingException
     */
    private ParcelFileDescriptor performAidlNetworkRequestV2(@NonNull NextcloudRequest request,
                                                             @Nullable InputStream requestBodyInputStream)
            throws IOException, RemoteException, NextcloudApiNotRespondingException {

        // Check if we are on the main thread
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new NetworkOnMainThreadException();
        }

        // Wait for api to be initialized
        final IInputStreamService service = waitForApi();

        // Log.d(TAG, request.url);
        request.setAccountName(getAccountName());
        request.setToken(getAccountToken());

        InputStream is;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(request);
            is = new ByteArrayInputStream(baos.toByteArray());
        }

        try (ParcelFileDescriptor input = pipeFrom(is, thread -> Log.d(TAG, "copy data from service finished"))) {
            return requestBodyInputStream == null
                    ? service.performNextcloudRequestV2(input)
                    : service.performNextcloudRequestAndBodyStreamV2(input, pipeFrom(requestBodyInputStream, thread -> Log.d(TAG, "copy data from service finished")));
        }
    }

    private static <T> T deserializeObject(InputStream is) throws IOException, ClassNotFoundException {
        return (T) new ObjectInputStream(is).readObject();
    }

    @VisibleForTesting
    static ExceptionResponse deserializeObjectV2(InputStream is) throws IOException, ClassNotFoundException {
        final ObjectInputStream ois = new ObjectInputStream(is);
        final ArrayList<PlainHeader> headerList = new ArrayList<>();
        Exception exception;
        try {
            exception = (Exception) ois.readObject();
        } catch (ClassNotFoundException e) {
            // The server app serializes the original exception object. If its class - or any
            // class in its cause chain - only exists in the server app (e.g.
            // com.owncloud.android.lib.common.network.CertificateCombinedException on SSL errors),
            // deserialization fails here. Surface a plain exception carrying the original type
            // name instead of a ClassNotFoundException that hides the actual error.
            exception = new Exception("The Nextcloud Files app responded with an error that could not"
                    + " be read by this app: " + e.getMessage()
                    + ". Check the server connection (e.g. SSL certificate) or the Files app log for the actual error.");
        }

        if (exception == null) {
            final String headers = (String) ois.readObject();
            final ArrayList<?> list = new Gson().fromJson(headers, ArrayList.class);

            for (Object o : list) {
                final Map<?, ?> header = (Map<?, ?>) o;
                headerList.add(new PlainHeader((String) header.get("name"), (String) header.get("value")));
            }
        }

        return new ExceptionResponse(headerList, exception);
    }

    public static class PlainHeader implements Serializable {
        private String name;
        private String value;

        public PlainHeader(String name, String value) {
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public String getValue() {
            return value;
        }

        private void writeObject(ObjectOutputStream oos) throws IOException {
            oos.writeObject(name);
            oos.writeObject(value);
        }

        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            name = (String) in.readObject();
            value = (String) in.readObject();
        }
    }

    record ExceptionResponse(
        @NonNull ArrayList<PlainHeader> headers,
        @Nullable Exception exception
    ) {
    }
}
