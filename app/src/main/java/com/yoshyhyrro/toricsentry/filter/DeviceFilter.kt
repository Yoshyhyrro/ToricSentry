package com.yoshyhyrro.toricsentry.filter

import java.util.concurrent.ConcurrentHashMap

class DeviceFilter(
    trustedMacAddresses: Set<String> = emptySet(),
    private val trustedVendorIds: Set<Int> = DEFAULT_TRUSTED_VENDOR_IDS,
    private val enableVendorIdWhitelist: Boolean = false
) {
    private val trustedMacSet: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        trustedMacAddresses.forEach { addTrustedMac(it) }
    }

    companion object {
        private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

        // Verified Bluetooth SIG Company Identifiers (excluding DIY MCU vendors like 0x02E5 Espressif)
        val DEFAULT_TRUSTED_VENDOR_IDS: Set<Int> = setOf(
            0x0006, // Microsoft Corporation
            0x004C, // Apple, Inc.
            0x0075, // Samsung Electronics Co. Ltd.
            0x009E, // Bose Corporation
            0x00E0, // Google LLC
            0x012D, // Sony Corporation
            0x0499, // Ruuvi Innovations Ltd.
            0x0AEB  // Square, Inc.
        )

        fun normalizeMac(macAddress: String): String? {
            val normalized = macAddress.trim().replace('-', ':').uppercase()
            return normalized.takeIf { MAC_REGEX.matches(it) }
        }
    }

    fun addTrustedMac(macAddress: String): Boolean {
        val normalized = normalizeMac(macAddress) ?: return false
        return trustedMacSet.add(normalized)
    }

    fun removeTrustedMac(macAddress: String): Boolean {
        val normalized = normalizeMac(macAddress) ?: return false
        return trustedMacSet.remove(normalized)
    }

    fun isKnownVendor(vendorId: Int?): Boolean =
        vendorId != null && vendorId in trustedVendorIds

    fun shouldIgnore(macAddress: String, vendorId: Int? = null): Boolean {
        val normalized = normalizeMac(macAddress) ?: macAddress.trim().uppercase()
        if (normalized in trustedMacSet) return true
        if (enableVendorIdWhitelist && isKnownVendor(vendorId)) return true
        return false
    }

    fun trustedMacs(): Set<String> = trustedMacSet.toSet()
}
