/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.registration

/** Replacement was refused before writing local credentials. The caller can retry after recovery. */
class AccountChangeBlocked : IllegalStateException("Local account change refused")

internal suspend fun StorageController.commitUnlessBlocked(): AccountChangeBlocked? = try {
  commitRegistrationData()
  null
} catch (blocked: AccountChangeBlocked) {
  blocked
}
