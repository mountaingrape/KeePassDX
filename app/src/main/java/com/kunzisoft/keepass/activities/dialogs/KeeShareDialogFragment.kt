/*
 * Copyright 2026 Jeremy Jamet / Kunzisoft.
 *
 * This file is part of KeePassDX.
 *
 *  KeePassDX is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  KeePassDX is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with KeePassDX.  If not, see <http://www.gnu.org/licenses/>.
 *
 */
package com.kunzisoft.keepass.activities.dialogs

import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AlertDialog
import androidx.core.os.BundleCompat
import com.google.android.material.textfield.TextInputLayout
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.activities.KeyGeneratorActivity
import com.kunzisoft.keepass.activities.helpers.ExternalFileHelper
import com.kunzisoft.keepass.activities.helpers.ExternalFileHelper.createFile
import com.kunzisoft.keepass.activities.helpers.ExternalFileHelper.openFile
import com.kunzisoft.keepass.activities.helpers.ExternalFileHelper.registerCreateFile
import com.kunzisoft.keepass.activities.helpers.ExternalFileHelper.registerOpenFile
import com.kunzisoft.keepass.database.ContextualDatabase
import com.kunzisoft.keepass.database.element.GroupId
import com.kunzisoft.keepass.database.element.node.NodeId
import com.kunzisoft.keepass.database.keeshare.KeeShareReference
import com.kunzisoft.keepass.keeshare.KeeShareSettings
import com.kunzisoft.keepass.utils.UriUtil.getDocumentFile
import com.kunzisoft.keepass.utils.UriUtil.takeUriPermission

/**
 * Configuration of the KeeShare reference of a group and of its container on this device
 */
class KeeShareDialogFragment : DatabaseDialogFragment() {

    private var mGroupId: GroupId? = null
    private var mDatabase: ContextualDatabase? = null
    private var mReference: KeeShareReference? = null
    private var mContainerUri: Uri? = null

    private var typeView: RadioGroup? = null
    private var passwordContainerView: TextInputLayout? = null
    private var passwordView: TextView? = null
    private var keepGroupsView: CompoundButton? = null
    private var containerNameView: TextView? = null
    private var statusView: TextView? = null

    private var mOpenContainerLauncher: ExternalFileHelper.OpenFileResultLauncher? = null
    private var mCreateContainerLauncher: ActivityResultLauncher<String>? = null
    private var mKeyGeneratorLauncher: ActivityResultLauncher<Intent>? = null
    // Generated password received before the database, applied once the dialog is filled
    private var mPendingGeneratedPassword: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mOpenContainerLauncher = registerOpenFile { uri ->
            uri?.let { assignContainer(it) }
        }
        mCreateContainerLauncher = registerCreateFile { uri ->
            uri?.let {
                activity?.contentResolver?.takeUriPermission(it)
                assignContainer(it)
            }
        }
        mKeyGeneratorLauncher = KeyGeneratorActivity.registerForGeneratedKeyResult(this) { keyGenerated ->
            keyGenerated?.let {
                val password = String(it)
                it.fill('\u0000')
                if (mDatabase == null) {
                    mPendingGeneratedPassword = password
                } else {
                    setPassword(password)
                }
            }
        }
    }

    private fun setPassword(password: String) {
        passwordView?.text = password
        passwordContainerView?.error = null
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val activity = activity ?: return super.onCreateDialog(savedInstanceState)
        val root = activity.layoutInflater.inflate(R.layout.fragment_keeshare, null)
        typeView = root.findViewById(R.id.keeshare_type)
        passwordContainerView = root.findViewById(R.id.keeshare_password_container)
        passwordView = root.findViewById(R.id.keeshare_password)
        keepGroupsView = root.findViewById(R.id.keeshare_keep_groups)
        containerNameView = root.findViewById(R.id.keeshare_container_name)
        statusView = root.findViewById(R.id.keeshare_status)
        root.findViewById<View>(R.id.keeshare_password_generate).setOnClickListener {
            mKeyGeneratorLauncher?.let { launcher ->
                KeyGeneratorActivity.launch(requireActivity(), launcher)
            }
        }
        root.findViewById<Button>(R.id.keeshare_container_choose).setOnClickListener {
            mOpenContainerLauncher?.let { openFile(it) }
        }
        root.findViewById<Button>(R.id.keeshare_container_create).setOnClickListener {
            mCreateContainerLauncher?.let { launcher ->
                val name = mDatabase?.getGroupById(mGroupId ?: return@let)?.title ?: "share"
                createFile(launcher, "$name.kdbx")
            }
        }
        mGroupId = arguments?.let { BundleCompat.getParcelable(it, KEY_GROUP_ID, NodeId::class.java) }
        savedInstanceState?.let {
            mContainerUri = BundleCompat.getParcelable(it, KEY_CONTAINER_URI, Uri::class.java)
        }

        val builder = AlertDialog.Builder(activity)
        builder.setTitle(R.string.keeshare_title)
            .setView(root)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> }
        return builder.create()
    }

    override fun onDatabaseRetrieved(database: ContextualDatabase) {
        super.onDatabaseRetrieved(database)
        if (mDatabase != null)
            return
        mDatabase = database
        val group = mGroupId?.let { database.getGroupById(it) }
        if (group == null || group.groupKDBX == null) {
            Toast.makeText(context, R.string.keeshare_not_available, Toast.LENGTH_LONG).show()
            dismiss()
            return
        }
        val groupUuid = group.nodeId.toString()
        mReference = database.getKeeShareReference(group)
        if (mContainerUri == null) {
            mContainerUri = KeeShareSettings.getContainerUri(requireContext(), database.fileUri, groupUuid)
        }
        val reference = mReference
        typeView?.check(
            when {
                reference == null -> R.id.keeshare_type_synchronize
                reference.isSynchronizing -> R.id.keeshare_type_synchronize
                reference.isImporting -> R.id.keeshare_type_import
                reference.isExporting -> R.id.keeshare_type_export
                else -> R.id.keeshare_type_inactive
            }
        )
        passwordView?.text = reference?.password ?: ""
        mPendingGeneratedPassword?.let {
            setPassword(it)
            mPendingGeneratedPassword = null
        }
        keepGroupsView?.isChecked = reference?.keepGroups ?: true
        updateContainerName()
        statusView?.text = statusText(
            KeeShareSettings.getStatus(requireContext(), database.fileUri, groupUuid)
        )
    }

    private fun assignContainer(uri: Uri) {
        mContainerUri = uri
        updateContainerName()
    }

    private fun containerName(): String? {
        val uri = mContainerUri ?: return null
        return try {
            uri.getDocumentFile(requireContext())?.name
        } catch (_: Exception) {
            null
        }
    }

    private fun updateContainerName() {
        containerNameView?.text = containerName() ?: getString(
            if (mContainerUri == null) R.string.keeshare_container_none else R.string.keeshare_error_missing
        )
    }

    private fun statusText(status: KeeShareSettings.Status?): String {
        if (status == null)
            return getString(R.string.keeshare_status_never)
        val time = DateUtils.getRelativeTimeSpanString(status.time).toString()
        return when (status.state) {
            KeeShareSettings.State.SUCCESS -> getString(R.string.keeshare_status_success, time)
            KeeShareSettings.State.OFFLINE ->
                getString(R.string.keeshare_status_offline, time) +
                        (status.message?.let { "\n$it" } ?: "")
            KeeShareSettings.State.ERROR ->
                getString(R.string.keeshare_status_error, status.message ?: "") + " ($time)"
            KeeShareSettings.State.NOT_CONFIGURED -> getString(R.string.keeshare_status_not_configured)
        }
    }

    override fun onResume() {
        super.onResume()
        // To prevent auto dismiss
        (dialog as AlertDialog?)?.getButton(Dialog.BUTTON_POSITIVE)?.setOnClickListener {
            approveIfValid()
        }
    }

    private fun approveIfValid() {
        val database = mDatabase ?: return
        val groupId = mGroupId ?: return
        val group = database.getGroupById(groupId) ?: return
        val type = when (typeView?.checkedRadioButtonId) {
            R.id.keeshare_type_synchronize -> KeeShareReference.SYNCHRONIZE
            R.id.keeshare_type_import -> KeeShareReference.IMPORT_FROM
            R.id.keeshare_type_export -> KeeShareReference.EXPORT_TO
            else -> KeeShareReference.INACTIVE
        }
        val password = passwordView?.text?.toString() ?: ""
        passwordContainerView?.error = null
        if (type != KeeShareReference.INACTIVE) {
            if (mContainerUri == null) {
                Toast.makeText(context, R.string.keeshare_container_required, Toast.LENGTH_LONG).show()
                return
            }
            if (password.isEmpty()) {
                passwordContainerView?.error = getString(R.string.keeshare_password_required)
                return
            }
        }
        // Keep the UUID and the path written by KeePassXC
        val currentReference = mReference
        val newReference = KeeShareReference(
            type = type,
            uuid = currentReference?.uuid ?: java.util.UUID.randomUUID(),
            path = currentReference?.path?.ifEmpty { null } ?: containerName() ?: "",
            password = password,
            keepGroups = keepGroupsView?.isChecked == true
        )
        KeeShareSettings.setContainerUri(
            requireContext(), database.fileUri, group.nodeId.toString(), mContainerUri
        )
        mDatabaseViewModel.synchronizeKeeShare(groupId, newReference.serialize())
        dismiss()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable(KEY_CONTAINER_URI, mContainerUri)
    }

    override fun onDestroyView() {
        typeView = null
        passwordContainerView = null
        passwordView = null
        keepGroupsView = null
        containerNameView = null
        statusView = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "KeeShareDialogFragment"
        private const val KEY_GROUP_ID = "KEY_GROUP_ID"
        private const val KEY_CONTAINER_URI = "KEY_CONTAINER_URI"

        fun getInstance(groupId: GroupId): KeeShareDialogFragment {
            return KeeShareDialogFragment().apply {
                arguments = Bundle().apply {
                    putParcelable(KEY_GROUP_ID, groupId)
                }
            }
        }
    }
}
