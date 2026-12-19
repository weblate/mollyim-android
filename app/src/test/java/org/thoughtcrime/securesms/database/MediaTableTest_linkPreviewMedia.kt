/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.database.MediaTable.Sorting
import org.thoughtcrime.securesms.database.loaders.GroupedThreadMediaLoader
import org.thoughtcrime.securesms.database.loaders.MediaLoader
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger

/**
 * Coverage for how the media overview queries treat a message that has both a link preview and an attachment.
 */
@Suppress("ClassName")
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class MediaTableTest_linkPreviewMedia {

  @get:Rule
  val recipients = RecipientTestRule()

  private val fixtures = GalleryMediaFixtures(recipients)

  companion object {
    private const val LINK_PREVIEWS = """[{"url":"https://signal.org","title":"Signal","description":"","date":0,"attachmentId":null}]"""

    @BeforeClass
    @JvmStatic
    fun setUpClass() {
      Log.initialize(SystemOutLogger())
    }
  }

  @Before
  fun enableBodyLinks() {
    mockkObject(CollieFlags)
    every { CollieFlags.previewIndependentSharedLinks } returns true
  }

  @After
  fun restoreEditionFlag() {
    unmockkObject(CollieFlags)
  }

  @Test
  fun `stable lists stored previews and skips body-only links`() {
    every { CollieFlags.previewIndependentSharedLinks } returns false
    val threadId = fixtures.createThread()
    fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    fixtures.insertMessage(threadId, body = "https://signal.org/body-only")

    val links = SignalDatabase.media.getLinkMediaForThread(threadId, Sorting.Newest).readRecords()
    val allMedia = SignalDatabase.media.getAllMediaForThread(threadId, Sorting.Newest, limit = 1).readRecords()

    assertThat(links.map { it.linkUrl }).containsExactly("https://signal.org")
    assertThat(allMedia.map { it.linkUrl }).containsExactly("https://signal.org")
  }

  @Test
  fun `given a document with a link preview, when I get document media, then the document is listed as a document`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    val pdf = fixtures.insertAttachment(messageId, contentType = "application/pdf")

    val records = SignalDatabase.media.getDocumentMediaForThread(threadId, Sorting.Newest).readRecords()

    assertThat(records).hasSize(1)
    assertThat(records[0].attachment?.attachmentId?.id).isEqualTo(pdf)
    assertThat(records[0].linkPreviewJson).isNull()
  }

  @Test
  fun `given a document with a link preview, when I get link media, then the link is listed without the document`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    fixtures.insertAttachment(messageId, contentType = "application/pdf")

    val records = SignalDatabase.media.getLinkMediaForThread(threadId, Sorting.Newest).readRecords()

    assertThat(records).hasSize(1)
    assertThat(records[0].attachment).isNull()
    assertThat(records[0].linkPreviewJson).isNotNull()
  }

  @Test
  fun `given a link preview with a thumbnail, when I get link media, then the thumbnail is listed as the link`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    val thumbnail = fixtures.insertAttachment(messageId, contentType = "image/jpeg")

    val records = SignalDatabase.media.getLinkMediaForThread(threadId, Sorting.Newest).readRecords()

    assertThat(records).hasSize(1)
    assertThat(records[0].attachment?.attachmentId?.id).isEqualTo(thumbnail)
    assertThat(records[0].linkPreviewJson).isNotNull()
  }

  @Test
  fun `given a video with a link preview, when I get gallery media, then the video is listed`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    val video = fixtures.insertAttachment(messageId, contentType = "video/mp4")

    assertThat(SignalDatabase.media.getGalleryMediaForThread(threadId, Sorting.Newest).readIds()).containsExactly(video)
    assertThat(SignalDatabase.media.getViewableGalleryMediaForThread(threadId, Sorting.Newest).map { it.attachment!!.attachmentId.id }).containsExactly(video)
    assertThat(SignalDatabase.media.getViewableGalleryMediaForAttachment(threadId, video)?.attachment?.attachmentId?.id).isEqualTo(video)
  }

  @Test
  fun `given a link preview with a thumbnail, when I get gallery media, then the thumbnail is excluded`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    fixtures.insertAttachment(messageId, contentType = "image/jpeg")

    assertThat(SignalDatabase.media.getGalleryMediaForThread(threadId, Sorting.Newest).readIds()).isEmpty()
    assertThat(SignalDatabase.media.getViewableGalleryMediaForThread(threadId, Sorting.Newest)).isEmpty()
  }

  @Test
  fun `given a document with a link preview, when I get all media, then both the document and the link are listed`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    val pdf = fixtures.insertAttachment(messageId, contentType = "application/pdf")

    val records = SignalDatabase.media.getAllMediaForThread(threadId, Sorting.Newest).readRecords()

    assertThat(records).hasSize(2)
    val document = records.single { it.linkPreviewJson == null }
    val link = records.single { it.linkPreviewJson != null }
    assertThat(document.attachment?.attachmentId?.id).isEqualTo(pdf)
    assertThat(link.attachment).isNull()
  }

  @Test
  fun `given a document with a link preview, when I get all media, then the document and the link keep a stable order`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    val pdf = fixtures.insertAttachment(messageId, contentType = "application/pdf")

    val newest = SignalDatabase.media.getAllMediaForThread(threadId, Sorting.Newest).readRecords()
    val oldest = SignalDatabase.media.getAllMediaForThread(threadId, Sorting.Oldest).readRecords()

    assertThat(newest.map { it.attachment?.attachmentId?.id }).containsExactly(pdf, null)
    assertThat(oldest.map { it.attachment?.attachmentId?.id }).containsExactly(null, pdf)
  }

  @Test
  fun `given a link preview with a thumbnail, when I get all media, then only the link is listed`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    fixtures.insertAttachment(messageId, contentType = "image/jpeg")

    val records = SignalDatabase.media.getAllMediaForThread(threadId, Sorting.Newest).readRecords()

    assertThat(records).hasSize(1)
    assertThat(records[0].linkPreviewJson).isNotNull()
  }

  @Test
  fun `all chats counts and pages only HTTPS body links and locally stored previews`() {
    val allChats = MediaTable.ALL_THREADS.toLong()
    val threadId = fixtures.createThread()
    val link = fixtures.insertMessage(threadId, body = "See HtTpS://signal.org")
    fixtures.insertMessage(threadId, body = "http://signal.org")
    fixtures.insertMessage(threadId, body = "https://signal.org/later", scheduledDate = 123)
    fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    val preview = fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS)
    fixtures.insertAttachment(preview)

    val media = SignalDatabase.media
    assertThat(media.getLinkMediaCountForThread(allChats)).isEqualTo(2)
    assertThat(media.getAllMediaCountForThread(allChats)).isEqualTo(2)
    assertThat(media.getLinkMediaForThread(allChats, Sorting.Newest).readRecords().map { it.messageId }).containsExactly(preview, link)
    assertThat(media.getAllMediaForThread(allChats, Sorting.Newest, limit = 1, offset = 1).readRecords().single().messageId).isEqualTo(link)
  }

  @Test
  fun `oldest pages and counts keep body links and attachments separate across chats at the same timestamp`() {
    val first = fixtures.createThread()
    val other = fixtures.createThread()
    val link = fixtures.insertMessage(first, body = "https://signal.org/first")
    val otherLink = fixtures.insertMessage(other, body = "https://signal.org/other")
    val image = fixtures.insertMessage(first, linkPreviews = null)
    fixtures.insertAttachment(image)
    val document = fixtures.insertMessage(first, body = "https://signal.org/file")
    fixtures.insertAttachment(document, contentType = "application/pdf")
    val preview = fixtures.insertMessage(first, linkPreviews = LINK_PREVIEWS)
    fixtures.insertAttachment(preview)
    SignalDatabase.writableDatabase.execSQL("UPDATE message SET date_received = 123")

    val media = SignalDatabase.media
    val allChats = MediaTable.ALL_THREADS.toLong()
    assertThat(media.getLinkMediaCountForThread(first)).isEqualTo(2)
    assertThat(media.getAllMediaCountForThread(first)).isEqualTo(4)
    assertThat(media.getAllMediaCountForThread(allChats)).isEqualTo(5)
    assertThat(media.getAllMediaForThread(first, Sorting.Oldest).readRecords().map { it.messageId }).containsExactly(link, image, document, preview)
    val pages = listOf(0, 2, 4).flatMap { media.getAllMediaForThread(allChats, Sorting.Oldest, limit = 2, offset = it).readRecords() }
    assertThat(pages.map { it.messageId }).containsExactly(link, otherLink, image, document, preview)
  }

  @Test
  fun `largest pages break ties between attachmentless links by message id even when received out of order`() {
    val allChats = MediaTable.ALL_THREADS.toLong()
    val threadId = fixtures.createThread()
    val first = fixtures.insertMessage(threadId, body = "https://signal.org/first")
    val second = fixtures.insertMessage(threadId, body = "https://signal.org/second")
    SignalDatabase.writableDatabase.execSQL("UPDATE message SET date_received = 1 WHERE _id = ?", arrayOf(second))

    val media = SignalDatabase.media
    val links = (0..1).map { media.getLinkMediaForThread(allChats, Sorting.Largest, limit = 1, offset = it).readRecords().single().messageId }
    val all = (0..1).map { media.getAllMediaForThread(allChats, Sorting.Largest, limit = 1, offset = it).readRecords().single().messageId }
    assertThat(links).containsExactly(first, second)
    assertThat(all).containsExactly(first, second)
  }

  @Test
  fun `given a message with previews disabled, when I get link media, then its body link is listed`() {
    val threadId = fixtures.createThread()
    fixtures.insertMessage(threadId, body = "A link https://signal.org/help")

    val records = SignalDatabase.media.getLinkMediaForThread(threadId, Sorting.Newest).readRecords()

    assertThat(records).hasSize(1)
    assertThat(records[0].attachment).isNull()
    assertThat(records[0].linkPreviewJson).isNull()
    assertThat(records[0].linkUrl).isEqualTo("https://signal.org/help")
  }

  @Test
  fun `a message with an ordinary attachment contributes only its attachment without a stored preview`() {
    val threadId = fixtures.createThread()
    val messageId = fixtures.insertMessage(threadId, body = "See https://signal.org/help")
    val attachmentId = fixtures.insertAttachment(messageId)

    val links = SignalDatabase.media.getLinkMediaForThread(threadId, Sorting.Newest).readRecords()
    val allMedia = SignalDatabase.media.getAllMediaForThread(threadId, Sorting.Newest).readRecords()

    assertThat(links).hasSize(0)
    assertThat(allMedia).hasSize(1)
    assertThat(allMedia.single().linkUrl).isNull()
    assertThat(allMedia.single().attachment?.attachmentId?.id).isEqualTo(attachmentId)
  }

  @Test
  fun `given a stored preview and a message body, when I get link media, then the preview url and title are retained`() {
    val threadId = fixtures.createThread()
    fixtures.insertMessage(threadId, linkPreviews = LINK_PREVIEWS, body = "https://signal.org")

    val record = SignalDatabase.media.getLinkMediaForThread(threadId, Sorting.Newest).readRecords().single()

    assertThat(record.linkUrl).isEqualTo("https://signal.org")
    assertThat(record.linkTitle).isEqualTo("Signal")
  }

  @Test
  fun `given a coarse body match without a valid link, when I read media, then the row is not renderable`() {
    val threadId = fixtures.createThread()
    fixtures.insertMessage(threadId, body = "This is not a valid preview https://localhost")

    val record = SignalDatabase.media.getLinkMediaForThread(threadId, Sorting.Newest).readRecords().single()

    assertThat(record.linkUrl).isNull()
    assertThat(record.attachment).isNull()
  }

  @Test
  fun `given body links in multiple messages, when I get all media with a limit, then newest rows are returned first`() {
    val threadId = fixtures.createThread()
    fixtures.insertMessage(threadId, body = "https://signal.org/old")
    fixtures.insertMessage(threadId, body = "https://signal.org/new")

    val records = SignalDatabase.media.getAllMediaForThread(threadId, Sorting.Newest, limit = 1).readRecords()

    assertThat(records).hasSize(1)
    assertThat(records[0].linkUrl).isEqualTo("https://signal.org/new")
  }

  @Test
  fun `given an invalid link candidate on the first page, when loading all media, then later valid links still fill the page`() {
    val threadId = fixtures.createThread()
    fixtures.insertMessage(threadId, body = "https://signal.org/old")
    fixtures.insertMessage(threadId, body = "https://signal.org/middle")
    fixtures.insertMessage(threadId, body = "https://localhost/private")

    val loader = GroupedThreadMediaLoader(
      ApplicationProvider.getApplicationContext<Application>(),
      MediaTable.ALL_THREADS.toLong(),
      MediaLoader.MediaType.ALL,
      Sorting.Newest,
      2
    )
    val grouped = requireNotNull(loader.loadInBackground())
    val records = buildList {
      for (section in 0 until grouped.sectionCount) {
        for (item in 0 until grouped.getSectionItemCount(section)) {
          add(grouped.get(section, item))
        }
      }
    }

    assertThat(records.map { it.linkUrl }).containsExactly("https://signal.org/middle", "https://signal.org/old")
  }
}
