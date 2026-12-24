package io.github.mangi.eta.ui.state

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoPickerFallbackTest {

    @Test
    fun detectsSystemPhotoPickerContentUrisAccurately() {
        assertTrue(
            AgentAttachmentController.isSystemPhotoPickerUri(
                "content://media/picker/0/com.android.providers.media.photopicker/media/100001",
            ),
        )
        assertTrue(
            AgentAttachmentController.isSystemPhotoPickerUri(
                "content://media/picker_get_content/0/com.android.providers.media.photopicker/media/100001",
            ),
        )
        assertTrue(
            AgentAttachmentController.isSystemPhotoPickerUri(
                "CONTENT://0@MEDIA/picker/0/com.android.providers.media.photopicker/media/42".replace("0@MEDIA", "foo.media"),
            ),
        )
        assertFalse(
            AgentAttachmentController.isSystemPhotoPickerUri(
                "content://com.android.providers.media.documents/document/image%3A123",
            ),
        )
        assertFalse(
            AgentAttachmentController.isSystemPhotoPickerUri(
                "/data/user/0/io.github.mangi.eta.coexist/files/agent-attachments/images/att.img",
            ),
        )
    }
}
