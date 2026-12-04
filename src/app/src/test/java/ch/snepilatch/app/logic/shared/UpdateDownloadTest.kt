package ch.snepilatch.app.logic.shared

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateDownloadTest {

    @Test
    fun onlyAGithubReleaseAsset_isDownloaded() {
        assertTrue(UpdateService.isGithubDownload("https://github.com/PianoNic/Snepilatch/releases/download/v1.0.0/app.apk"))
        assertFalse(UpdateService.isGithubDownload("http://github.com/PianoNic/Snepilatch/releases/download/v1.0.0/app.apk"))
        assertFalse(UpdateService.isGithubDownload("https://github.com.example.org/app.apk"))
        assertFalse(UpdateService.isGithubDownload("https://example.org/github.com/app.apk"))
        assertFalse(UpdateService.isGithubDownload("not a url"))
    }
}
