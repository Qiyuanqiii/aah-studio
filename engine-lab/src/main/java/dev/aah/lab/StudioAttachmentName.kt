package dev.aah.lab

import java.util.concurrent.CancellationException

/** The stable name belongs to tool scopes and receipts. Only the UI chooses a translated placeholder. */
internal data class StudioAttachmentName(val stable: String, val source: Source) {
    enum class Source { PROVIDER, UNNAMED, UNAVAILABLE }

    fun label(unnamed: String, unavailable: String) = when (source) {
        Source.PROVIDER -> stable
        Source.UNNAMED -> unnamed
        Source.UNAVAILABLE -> unavailable
    }

    companion object {
        fun pending(fallback: String) = StudioAttachmentName(fallback, Source.UNAVAILABLE)

        fun read(fallback: String, query: () -> String?): StudioAttachmentName = try {
            val name = query()?.takeIf { it.isNotBlank() }
            if (name == null) StudioAttachmentName("已选文件", Source.UNNAMED)
            else StudioAttachmentName(name, Source.PROVIDER)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            pending(fallback)
        }
    }
}
