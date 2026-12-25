package com.algithaproject.myserver.android

import androidx.core.content.FileProvider

/**
 * Dedicated FileProvider subclass for authority "${applicationId}.myserverfileprovider"
 * so Android never collides its ComponentName/mAuthority with Tauri's default
 * androidx.core.content.FileProvider ("${applicationId}.fileprovider").
 */
class MyServerFileProvider : FileProvider()
