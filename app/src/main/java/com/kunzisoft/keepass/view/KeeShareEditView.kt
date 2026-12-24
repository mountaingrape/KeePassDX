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
package com.kunzisoft.keepass.view

import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.util.AttributeSet
import android.view.View
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.database.keeshare.KeeShareReference
import com.kunzisoft.keepass.keeshare.KeeShareSettings
import java.util.UUID

/**
 * Collapsible panel to edit the KeeShare reference of a group and its container on this device.
 * Nothing is saved here, see [getModifiedReference] and [containerUri].
 */
class KeeShareEditView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : LinearLayout(context, attrs, defStyle) {

    private val headerView: TextView
    private val panelView: View
    private val typeView: MaterialAutoCompleteTextView
    private val helpView: View
    private val settingsView: View
    private val passwordContainerView: TextInputLayout
    private val passwordView: TextView
    private val keepGroupsView: CompoundButton
    private val containerView: TextInputLayout
    private val containerNameView: TextView

    // Saved values, to only validate and save a modification
    private var mReference: KeeShareReference? = null
    private var mSavedContainerUri: Uri? = null
    private var mStatusText: String? = null
    private var mInitialized = false
    private var mRestored = false

    private var type: Int = KeeShareReference.INACTIVE
        set(value) {
            field = value
            typeView.setText(context.getString(KeeShareSettings.TYPE_NAMES[value]), false)
            settingsView.isVisible = value != KeeShareReference.INACTIVE
        }

    var containerUri: Uri? = null
        set(value) {
            field = value
            updateContainer()
        }

    var onGeneratePasswordClickListener: (() -> Unit)? = null
    var onChooseContainerClickListener: (() -> Unit)? = null
    var onCreateContainerClickListener: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        inflate(context, R.layout.view_keeshare_edit, this)
        headerView = findViewById(R.id.keeshare_header)
        panelView = findViewById(R.id.keeshare_panel)
        typeView = findViewById(R.id.keeshare_type)
        helpView = findViewById(R.id.keeshare_help)
        settingsView = findViewById(R.id.keeshare_settings)
        passwordContainerView = findViewById(R.id.keeshare_password_container)
        passwordView = findViewById(R.id.keeshare_password)
        keepGroupsView = findViewById(R.id.keeshare_keep_groups)
        containerView = findViewById(R.id.keeshare_container)
        containerNameView = findViewById(R.id.keeshare_container_name)

        headerView.setOnClickListener {
            setExpanded(!panelView.isVisible)
            if (panelView.isVisible)
                scrollToPanel()
        }
        typeView.setSimpleItems(KeeShareSettings.TYPE_NAMES.map { context.getString(it) }.toTypedArray())
        typeView.setOnItemClickListener { _, _, position, _ ->
            type = position
            if (settingsView.isVisible)
                scrollToPanel()
        }
        findViewById<View>(R.id.keeshare_help_button).setOnClickListener {
            helpView.isVisible = !helpView.isVisible
        }
        findViewById<View>(R.id.keeshare_password_generate).setOnClickListener {
            onGeneratePasswordClickListener?.invoke()
        }
        containerNameView.setOnClickListener {
            onChooseContainerClickListener?.invoke()
        }
        findViewById<View>(R.id.keeshare_container_create).setOnClickListener {
            onCreateContainerClickListener?.invoke()
        }
    }

    /**
     * Show the saved values, without replacing the ones being edited
     */
    fun initialize(
        reference: KeeShareReference?,
        savedContainerUri: Uri?,
        status: KeeShareSettings.Status?
    ) {
        if (mInitialized)
            return
        mInitialized = true
        mReference = reference
        mSavedContainerUri = savedContainerUri
        mStatusText = KeeShareSettings.getStatusText(context, status)
        if (mRestored) {
            updateContainer()
            return
        }
        type = reference?.type ?: KeeShareReference.INACTIVE
        passwordView.text = reference?.password ?: ""
        keepGroupsView.isChecked = reference?.keepGroups ?: true
        containerUri = savedContainerUri
    }

    fun setPassword(password: String) {
        passwordView.text = password
        passwordContainerView.error = null
    }

    /**
     * Reference to save, null if neither the reference nor the container is modified
     */
    fun getModifiedReference(): KeeShareReference? {
        val currentReference = mReference
        if (!mInitialized || (currentReference == null && type == KeeShareReference.INACTIVE))
            return null
        // Keep the UUID and the path written by KeePassXC
        val reference = KeeShareReference(
            type = type,
            uuid = currentReference?.uuid ?: UUID.randomUUID(),
            path = currentReference?.path ?: containerNameView.text.toString(),
            password = passwordView.text.toString(),
            keepGroups = keepGroupsView.isChecked
        )
        return if (reference != currentReference || containerUri != mSavedContainerUri)
            reference else null
    }

    /**
     * Check the modified values and show the first error
     */
    fun isValid(): Boolean {
        passwordContainerView.error = null
        val reference = getModifiedReference()
        if (reference == null || !reference.isActive)
            return true
        when {
            reference.password.isEmpty() ->
                passwordContainerView.error = context.getString(R.string.keeshare_password_required)
            containerUri == null ->
                containerView.error = context.getString(R.string.keeshare_container_required)
            else -> return true
        }
        setExpanded(true)
        scrollToPanel()
        return false
    }

    private fun setExpanded(expanded: Boolean) {
        panelView.isVisible = expanded
        TextViewCompat.getCompoundDrawablesRelative(headerView).let {
            headerView.setCompoundDrawablesRelativeWithIntrinsicBounds(
                it[0], null,
                AppCompatResources.getDrawable(
                    context,
                    if (expanded) R.drawable.ic_arrow_up_white_24dp else R.drawable.ic_arrow_down_white_24dp
                ), null
            )
        }
    }

    private fun scrollToPanel() {
        // Once the panel is measured
        post { requestRectangleOnScreen(Rect(0, 0, width, height)) }
    }

    private fun updateContainer() {
        val name = KeeShareSettings.getContainerName(context, containerUri)
        containerNameView.setText(name)
        // The status is the one of the saved container
        containerView.helperText = when (containerUri) {
            null -> context.getString(R.string.keeshare_container_none)
            mSavedContainerUri -> mStatusText
            else -> null
        }
        // After the helper text, which replaces the error
        containerView.error = if (containerUri != null && name == null)
            context.getString(R.string.keeshare_error_missing) else null
    }

    override fun onSaveInstanceState(): Parcelable {
        return bundleOf(
            KEY_SUPER_STATE to super.onSaveInstanceState(),
            KEY_INITIALIZED to (mInitialized || mRestored),
            KEY_EXPANDED to panelView.isVisible,
            KEY_HELP to helpView.isVisible,
            KEY_TYPE to type,
            KEY_CONTAINER_URI to containerUri
        )
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        val bundle = state as Bundle
        super.onRestoreInstanceState(
            BundleCompat.getParcelable(bundle, KEY_SUPER_STATE, Parcelable::class.java)
        )
        mRestored = bundle.getBoolean(KEY_INITIALIZED)
        setExpanded(bundle.getBoolean(KEY_EXPANDED))
        helpView.isVisible = bundle.getBoolean(KEY_HELP)
        type = bundle.getInt(KEY_TYPE)
        containerUri = BundleCompat.getParcelable(bundle, KEY_CONTAINER_URI, Uri::class.java)
    }

    companion object {
        private const val KEY_SUPER_STATE = "KEY_SUPER_STATE"
        private const val KEY_INITIALIZED = "KEY_INITIALIZED"
        private const val KEY_EXPANDED = "KEY_EXPANDED"
        private const val KEY_HELP = "KEY_HELP"
        private const val KEY_TYPE = "KEY_TYPE"
        private const val KEY_CONTAINER_URI = "KEY_CONTAINER_URI"
    }
}
