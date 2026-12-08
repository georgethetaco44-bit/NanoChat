package dev.nanochat.ui.chat

import dev.nanochat.ai.MAX_IMAGES_PER_REQUEST
import dev.nanochat.data.AttachmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingAttachmentsTest {

    private fun image(name: String) = AttachmentEntity(
        kind = AttachmentEntity.KIND_IMAGE,
        name = name,
        path = "/tmp/$name",
    )

    private fun doc(name: String) = AttachmentEntity(
        kind = AttachmentEntity.KIND_DOCUMENT,
        name = name,
        text = "text of $name",
    )

    @Test
    fun `allows up to MAX_IMAGES_PER_REQUEST images across multiple batches and rejects overflow`() {
        val (batch1, overflow1) = partitionPendingAttachments(
            current = emptyList(),
            added = listOf(image("1.jpg"), image("2.jpg"), image("3.jpg")),
        )
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg"), batch1.map { it.name })
        assertTrue(overflow1.isEmpty())

        val (batch2, overflow2) = partitionPendingAttachments(
            current = batch1,
            added = listOf(image("4.jpg"), image("5.jpg"), image("6.jpg")),
        )
        assertEquals(MAX_IMAGES_PER_REQUEST, batch2.count { it.isImage })
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg", "4.jpg"), batch2.map { it.name })
        assertEquals(listOf("5.jpg", "6.jpg"), overflow2.map { it.name })
    }

    @Test
    fun `always allows document attachments even when max images are already pending`() {
        val fullImages = (1..MAX_IMAGES_PER_REQUEST).map { image("$it.jpg") }
        val (next, overflow) = partitionPendingAttachments(
            current = fullImages,
            added = listOf(doc("a.pdf"), doc("b.txt")),
        )
        assertEquals(MAX_IMAGES_PER_REQUEST + 2, next.size)
        assertEquals(listOf("a.pdf", "b.txt"), next.filter { !it.isImage }.map { it.name })
        assertTrue(overflow.isEmpty())
    }

    @Test
    fun `mixed batch of documents and images keeps all documents and only fitting images`() {
        val current = listOf(image("existing1.jpg"), doc("existing.pdf"), image("existing2.jpg"), image("existing3.jpg"))
        val added = listOf(
            doc("new1.txt"),
            image("fit.jpg"),
            doc("new2.md"),
            image("drop1.jpg"),
            image("drop2.jpg"),
            doc("new3.json"),
        )
        val (next, overflow) = partitionPendingAttachments(current, added)

        assertEquals(
            listOf(
                "existing1.jpg",
                "existing.pdf",
                "existing2.jpg",
                "existing3.jpg",
                "new1.txt",
                "fit.jpg",
                "new2.md",
                "new3.json",
            ),
            next.map { it.name },
        )
        assertEquals(listOf("drop1.jpg", "drop2.jpg"), overflow.map { it.name })
    }
}
