// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.data

import android.content.Context
import android.net.ConnectivityManager
import io.github.oytuncagil.ethertether.model.Ipv4Address
import io.github.oytuncagil.ethertether.model.Ipv4Subnet
import java.net.Inet4Address

/**
 * The IPv4 subnets of every network the phone uses now (Wi-Fi, mobile data, VPN), for the overlap
 * warning. Tethered links are not networks of the phone and are never listed.
 */
fun phoneNetworks(context: Context): List<Ipv4Subnet> = runCatching {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    // The replacement is a network callback; one look at the networks of this moment is enough here.
    @Suppress("DEPRECATION")
    val networks = manager.allNetworks
    networks.flatMap { manager.getLinkProperties(it)?.linkAddresses.orEmpty() }.mapNotNull { link ->
        val address = link.address as? Inet4Address ?: return@mapNotNull null
        Ipv4Address.parse(address.hostAddress.orEmpty())?.let { Ipv4Subnet.of(it, link.prefixLength) }
    }.distinct()
}.getOrDefault(emptyList())
