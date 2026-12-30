package com.chiku.ai

import android.content.Context
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils

data class RecentCallInfo(
    val number: String,
    val resolvedName: String,
    val callType: Int,
    val timestamp: Long
)

object ChikuContactsHelper {

    fun lookupContactName(context: Context, rawNumber: String): String? {
        val cleaned = rawNumber.trim()
        if (cleaned.isEmpty()) return null

        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(cleaned)
        )
        context.contentResolver.query(
            uri,
            arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }

        val targetDigits = normalizeDigits(cleaned)
        if (targetDigits.length < 7) return null

        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null,
            null,
            null
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                val phone = cursor.getString(numIdx) ?: continue
                if (PhoneNumberUtils.compare(cleaned, phone) ||
                    normalizeDigits(phone).endsWith(targetDigits.takeLast(10))
                ) {
                    return cursor.getString(nameIdx)
                }
            }
        }
        return null
    }

    fun getRecentCalls(context: Context, limit: Int = 10): List<RecentCallInfo> {
        val results = mutableListOf<RecentCallInfo>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE
            ),
            null,
            null,
            "${CallLog.Calls.DATE} DESC"
        )?.use { cursor ->
            val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
            val cachedIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
            val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
            val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)

            while (cursor.moveToNext() && results.size < limit) {
                val number = cursor.getString(numIdx).orEmpty()
                val cachedName = cursor.getString(cachedIdx)
                val name = cachedName?.takeIf { it.isNotBlank() }
                    ?: lookupContactName(context, number)
                    ?: number.ifBlank { "Unknown" }

                results.add(
                    RecentCallInfo(
                        number = number,
                        resolvedName = name,
                        callType = cursor.getInt(typeIdx),
                        timestamp = cursor.getLong(dateIdx)
                    )
                )
            }
        }
        return results
    }

    private fun normalizeDigits(input: String): String =
        input.filter { it.isDigit() }
}
