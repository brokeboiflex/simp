package com.anytech.simp.providers.data

/** Typed validated command models for all 15 `data.*` capabilities (`spec/modules/data/README.md`). */
internal sealed interface DataCommand

internal data class ContactsListCommand(
    val query: String? = null,
    val phone: String? = null,
    val limit: Int = DEFAULT_LIMIT,
    val offset: Int = 0,
) : DataCommand {
    companion object {
        const val DEFAULT_LIMIT = 50
    }
}

internal data class ContactPhoneInput(
    val number: String,
    val type: String = "mobile",
    val label: String? = null,
)

internal data class ContactEmailInput(
    val address: String,
    val type: String = "other",
    val label: String? = null,
)

internal data class ContactOrganizationInput(
    val company: String? = null,
    val title: String? = null,
)

internal data class ContactsUpsertCommand(
    val lookupKey: String? = null,
    val displayName: String,
    val phones: List<ContactPhoneInput>? = null,
    val emails: List<ContactEmailInput>? = null,
    val organization: ContactOrganizationInput? = null,
    val note: String? = null,
) : DataCommand

internal data class ContactsDeleteCommand(
    val lookupKey: String,
) : DataCommand

internal data object ClipboardGetCommand : DataCommand

internal data class ClipboardSetCommand(
    val text: String,
) : DataCommand

internal data class FilesListCommand(
    val path: String,
    val limit: Int = DEFAULT_LIMIT,
    val offset: Int = 0,
) : DataCommand {
    companion object {
        const val DEFAULT_LIMIT = 200
    }
}

internal data class FilesStatCommand(
    val path: String,
) : DataCommand

internal data class FilesMkdirCommand(
    val path: String,
    val parents: Boolean = true,
) : DataCommand

internal data class FilesDeleteCommand(
    val path: String,
    val recursive: Boolean = false,
) : DataCommand

internal data class FilesPullCommand(
    val path: String,
    val streamId: String,
) : DataCommand

internal data class FilesPushCommand(
    val path: String,
    val streamId: String,
    val mode: String = "overwrite",
    val parents: Boolean = true,
) : DataCommand

internal data class AppsListCommand(
    val includeSystem: Boolean = false,
    val query: String? = null,
    val limit: Int = DEFAULT_LIMIT,
    val offset: Int = 0,
) : DataCommand {
    companion object {
        const val DEFAULT_LIMIT = 200
    }
}

internal data class AppsLaunchCommand(
    val packageName: String,
) : DataCommand

internal data class AppsInstallCommand(
    val streamId: String,
    val allowDowngrade: Boolean = false,
    val grantRuntimePermissions: Boolean = false,
) : DataCommand

internal data class AppsUninstallCommand(
    val packageName: String,
    val keepData: Boolean = false,
) : DataCommand
