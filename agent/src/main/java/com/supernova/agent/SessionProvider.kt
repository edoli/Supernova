package com.supernova.agent

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object SessionContract {
    const val SHELL_UID = 2000
    const val AUTHORITY = BuildConfig.APPLICATION_ID + ".porter.api"
    const val DELIVER = "sendBinder"
    const val BINDER = "eu.darken.porter.server.extra.BINDER"
    const val LIFETIME = "owner"
}

// A DUMP-protected, shell-only inbox. No Binder or data can be retrieved by clients.
class SessionProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != SessionContract.SHELL_UID || method != SessionContract.DELIVER) return null
        val binder = extras?.getBinder(SessionContract.BINDER) ?: return null
        synchronized(current) {
            if (current.value?.asBinder()?.isBinderAlive == true) return null
            val session = IPorterSession.Stub.asInterface(binder)
            val identity = Binder.clearCallingIdentity()
            try {
                if (session.serverUid != SessionContract.SHELL_UID) return null
                binder.linkToDeath({
                    synchronized(current) { current.compareAndSet(session, null) }
                }, 0)
                current.value = session
                return Bundle().apply { putBinder(SessionContract.LIFETIME, owner) }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        private val owner = Binder()
        private val current = MutableStateFlow<IPorterSession?>(null)
        val session = current.asStateFlow()
        @JvmStatic fun connectedSession(): IPorterSession? = current.value
    }
}
