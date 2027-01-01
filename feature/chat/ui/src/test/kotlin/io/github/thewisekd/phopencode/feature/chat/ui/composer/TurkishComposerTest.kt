package io.github.thewisekd.phopencode.feature.chat.ui.composer

import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatFailure
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerAction
import io.github.thewisekd.phopencode.feature.chat.logic.contract.SendFailure
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Level 36 has no arm64 Linux runtime, so the Pi runs 26 only; CI runs both. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "tr")
class TurkishComposerTest : ComposerLanguageContract() {
    override val strings = ExpectedComposerStrings(
        attach = "Görsel ekle",
        showImages = "Ekli görselleri göster",
        fourImages = "Ekli görsel sayısı: 4",
        removeSecond = "2. görseli kaldır",
        rejected = "Bu görsel eklenemedi. Daha küçük bir PNG, JPEG veya WebP görseli seçin.",
        full = "Her mesaja en fazla 4 görsel ekleyebilirsiniz.",
        reattach = "Yeniden denemeden önce görselleri tekrar ekleyin.",
        smallerImages = "Daha küçük görseller kullanın.",
        unavailable = "Eklenen görsele artık erişilemiyor.",
        sendReasons = mapOf(
            SendFailure.Http(502) to "Sunucu HTTP 502 yanıtı verdi.",
            SendFailure.Http(413) to "Mesaj çok büyük (HTTP 413).",
            SendFailure.Http(429) to "Sunucu HTTP 429 yanıtı verdi.",
            SendFailure.Network to "Ağ hatası. İki kez göndermemek için sohbet geçmişini kontrol edin.",
            SendFailure.Timeout to "İstek zaman aşımına uğradı. İki kez göndermemek için sohbet geçmişini kontrol edin.",
            SendFailure.MalformedResponse to "Sunucu yanıtı okunamadı. İki kez göndermemek için sohbet geçmişini kontrol edin.",
            SendFailure.VersionTooOld to "Sunucu sürümü çok eski.",
        ),
        fieldHint = "Mesaj yaz… komutlar için /, dosyalar için @",
        send = "Gönder",
        stop = "Durdur",
        sending = "Mesaj gönderiliyor…",
        stopping = "Çalışma durduruluyor…",
        steer = "Hemen yönlendir",
        queue = "Sıraya koy",
        failed = mapOf(
            ComposerAction.Send to "Mesaj gönderilemedi.",
            ComposerAction.Stop to "Çalışma durdurulamadı.",
        ),
        reasons = mapOf(
            ChatFailure.NotConnected to "Sunucuyla bağlantı yok. Geri dönüp yeniden bağlanın.",
            ChatFailure.Unreachable to "Sunucuya ulaşılamadı. Bağlantıyı denetleyip yeniden deneyin.",
            ChatFailure.Unauthorized to "Sunucu kimlik bilgilerini reddetti.",
            ChatFailure.NotFound to "Oturum artık yok; başka bir cihazdan silinmiş olabilir.",
            ChatFailure.Conflict to "Oturum meşgul ya da bu arada değiştirildi.",
            ChatFailure.Rejected to "Sunucu isteği reddetti.",
            ChatFailure.ServerFailed to "Sunucuda bir hata oluştu.",
            ChatFailure.Unknown to "Beklenmeyen bir hata oluştu.",
        ),
    )
}
