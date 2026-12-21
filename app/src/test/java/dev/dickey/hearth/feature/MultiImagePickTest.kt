package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.ImageLogic
import dev.dickey.hearth.feature.chat.Prepared
import dev.dickey.hearth.model.ImageData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #8: one photo-picker pass attaches several images, in order, with a soft cap of 10. */
class MultiImagePickTest {
    private fun img(n: Int) = ImageData("b64-$n", "image/jpeg")
    private fun ok(n: Int) = Prepared.Ok(img(n))
    private val batch = (1..3).map(::ok)

    @Test fun `all picks fit, order is kept and no notice appears`() {
        val (images, notice) = ImageLogic.mergeBatch(emptyList(), batch)
        assertEquals(listOf(img(1), img(2), img(3)), images)
        assertNull(notice)
    }

    @Test fun `existing attachments come first and picks append after them`() {
        val (images, notice) = ImageLogic.mergeBatch(listOf(img(0)), batch)
        assertEquals(listOf(img(0), img(1), img(2), img(3)), images)
        assertNull(notice)
    }

    @Test fun `picks beyond the soft cap are dropped with a quiet notice`() {
        val ten = (1..10).map(::ok)
        val (images, notice) = ImageLogic.mergeBatch(emptyList(), ten + ok(11))
        assertEquals(10, images.size)
        assertEquals(img(10), images.last())
        assertEquals("Only 10 photos can be attached at a time", notice)
    }

    @Test fun `a partial pick when some are already attached drops the overflow`() {
        val existing = (1..8).map(::img)
        val (images, notice) = ImageLogic.mergeBatch(existing, (9..12).map(::ok))
        assertEquals(10, images.size)
        assertEquals(img(10), images.last())
        assertEquals("Only 2 photos can be attached at a time", notice)
    }

    @Test fun `composer already full: nothing attaches and the cap notice shows`() {
        val existing = (1..10).map(::img)
        val (images, notice) = ImageLogic.mergeBatch(existing, batch)
        assertEquals(existing, images)
        assertEquals("Up to 10 photos at a time", notice)
    }

    @Test fun `a failed photo shows its line and the good ones still attach`() {
        val (images, notice) = ImageLogic.mergeBatch(emptyList(), listOf(ok(1), Prepared.Failed("Too large"), ok(2)))
        assertEquals(listOf(img(1), img(2)), images)
        assertEquals("Too large", notice)
    }

    @Test fun `empty batch changes nothing`() {
        val (images, notice) = ImageLogic.mergeBatch(listOf(img(0)), emptyList())
        assertEquals(listOf(img(0)), images)
        assertNull(notice)
    }

    @Test fun `picksFitting never goes negative and the notice text follows the cap`() {
        assertEquals(10, ImageLogic.picksFitting(0))
        assertEquals(3, ImageLogic.picksFitting(7))
        assertEquals(0, ImageLogic.picksFitting(10))
        assertEquals(0, ImageLogic.picksFitting(15))
        assertNull(ImageLogic.pickNotice(9, 1))
        assertEquals("Only 1 photo can be attached at a time", ImageLogic.pickNotice(9, 2))
    }
}