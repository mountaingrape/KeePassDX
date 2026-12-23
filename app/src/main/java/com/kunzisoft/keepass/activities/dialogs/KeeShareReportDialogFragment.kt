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
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import com.kunzisoft.keepass.BuildConfig
import com.kunzisoft.keepass.R
import com.kunzisoft.keepass.timeout.copyToClipboard

/**
 * TODO Remove after the KeeShare tests.
 * Technical report of a failed KeeShare synchronization, only used by the debug build
 */
class KeeShareReportDialogFragment : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val report = "KeePassDX ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE}" +
                " (API ${Build.VERSION.SDK_INT})\n\n" +
                (arguments?.getString(KEY_REPORT) ?: "")
        return AlertDialog.Builder(requireActivity())
            .setTitle(R.string.keeshare_title)
            .setMessage(report)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.menu_copy) { _, _ ->
                context?.copyToClipboard(getString(R.string.keeshare_title), report, sensitive = false)
            }
            .create()
    }

    companion object {
        const val TAG = "KeeShareReportDialogFragment"
        private const val KEY_REPORT = "KEY_REPORT"
        // The arguments are saved with the state of the activity, whose size is limited
        private const val MAX_REPORT_LENGTH = 50_000

        fun getInstance(report: String): KeeShareReportDialogFragment {
            return KeeShareReportDialogFragment().apply {
                arguments = Bundle().apply {
                    putString(KEY_REPORT, report.take(MAX_REPORT_LENGTH))
                }
            }
        }
    }
}
