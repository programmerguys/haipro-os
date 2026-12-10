// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.field

/**
 * The broker's default sensitive-app list (`SensitiveAppPolicy.DEFAULT_SENSITIVE_PACKAGES`: payments, banks, crypto
 * wallets, password managers, authenticators), mirrored here because Home cannot load broker classes. It feeds the
 * `sensitiveApp` input of `fusion.field.eligibility`; the Assistant drops the invocation target for these apps and the
 * broker refuses to write into them as well, so this is the first of three checks, not the only one.
 * `FieldSensitiveAppsTest` fails when the two lists drift.
 */
object FieldSensitiveApps {
  val PACKAGES: Set<String> = setOf(
    "com.eg.android.AlipayGphone",
    "com.paypal.android.p2pmobile",
    "com.revolut.revolut",
    "com.mercury.bank",
    "com.transferwise.android",
    "com.venmo",
    "com.squareup.cash",
    "com.google.android.apps.walletnfcrel",
    "com.unionpay",
    "com.stripe.android.dashboard",
    "com.icbc",
    "com.chinamworld.main",
    "com.chinamworld.bocmbci",
    "com.android.bankabc",
    "cmb.pb",
    "com.chase.sig.android",
    "com.infonow.bofa",
    "com.wf.wellsfargomobile",
    "com.citi.citimobile",
    "com.monzo.android",
    "uk.co.hsbc.hsbcukmobilebanking",
    "com.coinbase.android",
    "com.binance.dev",
    "io.metamask",
    "com.wallet.crypto.trustapp",
    "com.google.android.apps.authenticator2",
    "com.azure.authenticator",
    "com.authy.authy",
    "com.onepassword.android",
    "com.agilebits.onepassword",
    "com.x8bit.bitwarden",
    "com.dashlane",
    "keepass2android.keepass2android",
    "com.android.keychain",
  )

  fun contains(packageName: String): Boolean = packageName in PACKAGES
}
