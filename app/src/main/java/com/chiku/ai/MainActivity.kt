private val runtimePermissionsLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
) { results ->
    val recentCalls = if (results[Manifest.permission.READ_CALL_LOG] == true &&
        results[Manifest.permission.READ_CONTACTS] == true
    ) {
        ChikuContactsHelper.getRecentCalls(this, limit = 5)
    } else {
        emptyList()
    }
    // recentCalls ko UI/ChikuBrain context mein pass karo
}

private fun requestCorePermissions() {
    val perms = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.READ_CALL_LOG)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()
    runtimePermissionsLauncher.launch(perms)
}
