# Güvenlik modeli

<p><a href="SECURITY-MODEL.md">English</a> | <strong>Türkçe</strong></p>

Bu belge Phopencode'un neyi, nasıl koruduğunu ve korumasının nerede bittiğini anlatır: telefonda
neyin saklandığı, ağ üzerinden neyin gittiği, sunucu anahtarlarına nasıl güvenildiği ve
telefonunu, sunucunu ya da ntfy konunu ele geçiren birinin neler yapabileceği. Kurulum
[INSTALL.tr.md](INSTALL.tr.md) dosyasında anlatılır; güvenlik açıkları
[SECURITY.md](../SECURITY.md) dosyasında anlatıldığı gibi bildirilir.

Yayımlanan en son APK **v0.2.0**'dır. **P16**, **P17** ya da **P18** ile işaretlenen değişiklikler daha
sonra kaynak koda eklendi. Kaynak kod hâlâ aynı sürüm numarasını taşısa da bu değişiklikler o
APK'da yoktur.

## Kısaca

- Telefon opencode API'sine SSH üzerinden ulaşır; `opencode serve` yalnızca `127.0.0.1`'i dinler.
  İsteğe bağlı port tıklatma (P17), SSH dışında şifresiz TCP ya da UDP paketleri gönderir.
- Uygulama yalnızca canlı önizleme ekranı açıkken gelen bağlantıları dinler. Telefonun
  `127.0.0.1` adresinde, rastgele bir portta bir köprü dinler ve yalnızca o oturum için üretilen
  gizli değeri taşıyan isteklere cevap verir. Bkz. [Canlı önizleme](#canlı-önizleme).
- Bir sunucunun anahtarını ilk bağlantıda sen onaylarsın; değişen bir anahtar bağlantıyı
  durdurur.
- Parolalar, özel anahtarlar, anahtar parolaları ve ntfy ayarları telefonda, Android Keystore'da
  tutulan bir anahtarla şifrelenir; uygulamanın sakladığı hiçbir şey yedeğe girmez.
- Ajan bildirimleri sunucundan ntfy üzerinden gelir ve yalnızca sabit metin taşır. Telefon
  ayrıca bağlantı ve dosya aktarımı için yerel bildirimler gösterir.
- Hiçbir türden analiz, çökme raporlama, reklam ya da izleme yoktur.

## Tehdit modeli

### Korunanlar

- SSH kimlik bilgilerin: parolalar, özel anahtarlar ve onların parolaları.
- `opencode serve` sunucularının parolaları.
- Kodun, oturumların ve opencode ile paylaştığın ekler dahil yapay zekâ konuşmaların.
- Bildirimlerine erişim sağlayan ntfy konusu.
- Uygulamanın zarar vermemesi ve ele geçirmemesi gereken sunucunun kendisi.

### Güvenilenler

- **Sunucun ve onun SSH kullanıcısı.** Uygulama o kullanıcı olarak çalışır ve sunucunun
  gönderdiğini gösterir. Sunucuyu denetleyen, uygulamanın ne gördüğünü de denetler.
- **Android ve telefonun kilit ekranı.** Uygulama Android'in uygulama yalıtımına, dosya tabanlı
  şifrelemesine ve Android Keystore'a dayanır. İsteğe bağlı uygulama kilidi (P18) de kimliğini
  doğrulamak için Android'e güvenir.
- **Onayladığın SSH sunucu anahtarı.** Bir saldırganın anahtarını onaylarsan ortadaki adam
  saldırısına karşı koruma ortadan kalkar.
- **ntfy sunucusu** (varsayılan olarak `ntfy.sh`): bildirimlerin gizliliği için değil, iletimi
  için. Konuyu ve sabit metni görür.

### Kapsam dışı olanlar

- Root yapılmış, yüksek yetkili kötü amaçlı yazılımla ele geçirilmiş ya da kilidi açıkken başkası
  tarafından kullanılan bir telefon.
- Ele geçirilmiş bir sunucu ya da SSH hesabı.
- opencode'un kendisinin, çağırdığı model sağlayıcılarının ve ajanın sunucunda çalıştırdığı kodun
  güvenliği.

## Telefonda saklananlar

Her şey uygulamanın, diğer uygulamaların okuyamadığı özel depolama alanındadır.

| Veri | Nasıl saklanır |
|---|---|
| SSH parolaları, özel anahtarlar, anahtar parolaları, opencode sunucu parolaları, ntfy konusu ve ntfy sunucusu | Şifreli, aşağıya bak |
| Port tıklatma dizileri ve bekleme süreleri (P17) | `SecretStore` içinde şifreli; profilde yalnızca bir `SecretRef` tutulur |
| Sunucu profilleri: ad, adres, port, kullanıcı adı, opencode portu | DataStore dosyası; gizli bilgilere yalnızca başvuru tutar, onların kendisini asla |
| Onaylanmış sunucu anahtarları: adres, port, SHA-256 parmak izi | DataStore dosyası |
| SSH anahtar listesi: ad, tür, parmak izi, açık anahtar | DataStore dosyası; özel anahtarlara yalnızca başvuru tutar, onların kendisini asla |
| Sunucu başına son klasörler ve ayarlar (dil, tema, dosya boyutu sınırı) | DataStore dosyaları |
| Uygulama kilidi (P18): açık olup olmadığı, bekleme süresi ve değişiklik sayacı | Ayrı bir DataStore dosyası (`app_lock.json`); başlangıçta kapalı, süre: hemen |
| Kullanım kılavuzu tamamlandı ya da atlandı (`guideSeen`), ilk önizleme notu kabul edildi (`previewNoticeAccepted`) | DataStore'da tutulan iki değer; başlangıçta ikisi de `false` |
| Bildirim izni istendi (`keepalive_notifications_asked`), bağlantı bilerek kesildi (`restore_disconnected`) | Yedeklenmeyen klasörde işaret dosyaları |

**Gizli bilgiler.** Her gizli bilgi [Tink](https://developers.google.com/tink) ile AES-256-GCM
kullanılarak şifrelenir. Tink anahtar kümesi de Android Keystore'da duran ve oradan hiç çıkmayan
bir AES-256-GCM anahtarıyla şifrelenir. Dosyalar uygulamanın yedeklenmeyen klasöründedir; dosya
adları özetlerdir, yani hangi dosyanın hangi gizli bilgi olduğunu belli etmez. Android, uygulama
kaldırılınca Keystore anahtarını siler; böylece kurulumdan sonra kalan dosya kopyaları çözülemez.

**Yedek yok.** Yedekleme kapalıdır (`android:allowBackup="false"`) ve veri aktarım kuralları her
depolama alanını bulut yedeğinin ve cihazdan cihaza aktarımın dışında tutar. Sunucuların ve
anahtarların hiçbir yedeğe girmez.

**İşinin kopyası yok.** Uygulama kodunu, oturumlarını ya da konuşmalarını diske kaydetmez;
gösterirken onları sunucudan yükler. İndirdiğin bir dosya yalnızca sistem dosya seçicisinde
seçtiğin yere gider. Sohbetten kopyaladığın metin Android panosuna gider.

**Ekran yakalama (P18).** Phopencode, sohbet dahil tüm ekranlarda varsayılan olarak ekran
görüntüsü ve ekran kaydı almana izin verir. Paylaşmadan önce gizli bilgilerin görünmediğini
kontrol et. Android 13 ve üzerinde `MainActivity`, uygulama içeriğini son uygulamalar ekranında
gizlemek için `setRecentsScreenshotEnabled(false)` çağrısını yapar. Daha eski sürümlerde son
uygulamalar ekranında en son açtığın ekran görünebilir.

### Uygulama kilidi (P18)

**Ayarlar → Uygulama kilidi** varsayılan olarak kapalıdır. Açmak için Android'de kimlik
doğrulamanın kullanılabilir olması gerekir. `BiometricPrompt` cihazın PIN'ini, desenini ya da
parolasını (`DEVICE_CREDENTIAL`) veya biyometrik doğrulamayı kabul eder. API 30 ve üzerinde
`BIOMETRIC_STRONG`, API 26–29'da daha zayıf algılayıcıları da kabul eden `BIOMETRIC_WEAK`
kullanılır. Phopencode bu denetim için PIN, parola ya da biyometrik veri saklamaz.

Kilitliyken `phopencode://pending` gibi bildirim bağlantılarıyla açılanlar dahil uygulama
ekranları hem kullanıcıdan hem de TalkBack'ten gizlenir. Uygulama sıfırdan başladığında ve arka
planda bekleme süresi (hemen, 1 dakika veya 5 dakika) dolduktan sonra döndüğünde doğrulama
gerekir. Telefonu döndürmek tek başına uygulamayı kilitlemez. Doğrulamayı iptal edersen ya da
cihazda doğrulama yapılamazsa kilitli ekranın içeriği gizli kalır. Android'in ekran kilidini
yeniden ayarla ve tekrar denemek için **Kilidi aç**'a dokun. Kilidi devre dışı bırakmak için
yeniden doğrulama gerekir. Kilit ayarlarını değiştirdiğinde ya da tüm verileri sildiğinde,
devam eden doğrulamanın sonucu geçersiz olur. Doğrulama tamamlanmadan önce aynı ayarlara
geri dönsen bile bu sonuç kullanılamaz.

Diğer ayarların saklandığı dosya bozulup sıfırlansa da kilit ayarları korunur. Kilit dosyasının
kendisi bozulursa uygulama bekleme süresi tanımadan kimlik doğrulaması ister.

Kilit arayüzü korur. Ek şifreleme sağlamaz, kayıtlı anahtarın her kullanımında doğrulama
istemez, SSH bağlantısını kesmez ve bildirimleri gizlemez.

### Sohbet taslakları ve ekleri (P18)

**Sohbete gönder** mesaj göndermeden etkin sohbete döner. `ChatHandoffStore` yalnızca bellekte,
oturum başına bir, mevcut bağlantıda toplam en fazla dört bekleyen öğe tutar. Her öğe en fazla
8 KiB UTF-8 metin, proje köküne göre bir dosya yolu ve bir görsel taşıyabilir. Sohbet öğeyi bir
kez alır. Bağlantı kesildiğinde, sunucu değiştiğinde ya da tüm veriler silindiğinde bekleyen
öğeler temizlenir.

- **Eklenen metin.** Konsol, dosya veya fark alıntısı düzenlenebilir taslağın parçası olur.
  Kaynak ekranı kapatmak veya bekleyen öğeyi temizlemek bu metni silmez. Phopencode taslağı
  bellekte tutar; loglara, diske ya da Android'in kaydettiği duruma (`Bundle`) yazmaz.
  Klavyen, yazdığın metin gibi bu metni de görebilir. Konsol köprünün gizli değerini kaldırır;
  alıntı hazırlanırken tanınan web adreslerinden kimlik bilgileri, sorgular ve `#` ile başlayan
  kısımlar çıkarılır. Başka gizli bilgiler ve güvenilmeyen talimatlar kalabilir. Göndermeden
  önce taslağı incele.
- **Dosya ekleri.** Dosya ve Git işlemleri dosya yolunu ayrıca ekler. Tek bir satır ya da
  değişiklik bloğu seçsen bile opencode bu yoldan sunucudaki **dosyanın tamamını** okuyabilir.
  İçerik ekranda gördüğün sürümden farklı olabilir. 8 KiB sınırı yalnızca alıntı için geçerlidir.
  Sadece alıntıyı göndermek için dosya ekini kaldır. Eki kaldırmak metni, metni silmek de eki
  kaldırmaz. Dosya yolu ile eklenen bir sunucu görseli telefondaki fotoğraf işlemlerinden geçmez.
- **Fotoğraflar.** Android'in fotoğraf seçicisi (`PickVisualMedia`) geniş depolama izni
  gerektirmeden seçilen görsele erişim verir. Seçilen JPEG, PNG ve WebP dosyalarının sınırları
  4 MiB, toplam 64 milyon piksel ve kenar başına 32768 pikseldir. Uygulama pikselleri yeniden
  işleyip genel bir dosya adıyla kodlar ve EXIF/GPS üst verilerini kaldırır. Asıl dosya değişmez.
- **Önizleme ekran görüntüleri.** İstediğinde uygulama WebView'de görünen kısmı EXIF/GPS verisi
  içermeyen yeni bir JPEG'e çizer. Korumalı pencerenin ekran görüntüsünü almaz; uygulama
  düğmeleri ve sayfanın geri kalanı görüntüye girmez. Fotoğraflarda da ekran görüntülerinde de
  görünen gizli bilgiler maskelenmez.
- **Görsellerin saklanma süresi.** Mesaj başına en fazla dört görsel eklenebilir. Her birinin
  uzun kenarı en fazla 2048 piksel, Base64 öncesi boyutu en fazla 4 MiB'tır. Ekler ve küçük
  resimler yalnızca bellekte tutulur; disk önbelleğine, loglara ya da kayıtlı duruma yazılmaz.
  Görseli kaldırdığında, sohbeti kapattığında veya mesaj göndermeyi denediğinde, deneme başarısız
  olsa bile, uygulama görsel verilerini temizler. Başarısız gönderimde metin ve dosya yolları kalır.

Mesajı gönderdiğinde metin, dosya yolları ve gömülü görseller SSH üzerinden opencode'a ulaşır.
Sunucu bunları oturumda saklayabilir ve içeriği yapılandırılmış model sağlayıcısıyla paylaşabilir.
Yerel verileri silmek bu kopyaları kaldırmaz.

### Yerel verileri silme

**Ayarlar → Tüm verileri sil** işlemini onayladığında önce SSH bağlantısı kesilir. Ardından
`deleteAllData()` gizli bilgileri (ntfy ayarları dahil), profilleri, onaylı sunucu anahtarlarını,
SSH anahtar listesini, son klasörleri ve tercihleri siler. Kılavuz ve önizleme tercihleri de
sıfırlanır. P18'de uygulama kilidi ve bekleme süresi varsayılan değerlerine döner, sohbete
aktarılmayı bekleyen öğeler temizlenir. Uygulama tamamlanan indirmeleri, sistem panosunu,
ntfy'daki abonelikleri ya da sunucularındaki verileri silmez. Önce sunucudaki bildirim servisini kaldır; bkz.
[INSTALL.tr.md](INSTALL.tr.md#her-şeyi-kaldırma).

**P16** ile v0.2.0'daki temizliğin kapsamı genişledi:

- Önce gizli bilgiler silinir. Uygulama önbellekteki Tink şifreleme nesnesini bırakır; şifreli
  anahtar kümesini, kalan `keyset*.tmp` dosyalarını ya da gizli kayıtları silmeden önce Android
  Keystore'daki ana anahtarı silmeyi dener. Gizli bilgilerin klasörü okunamasa bile bu adım atlanmaz.
- Beceri ve kayıt kataloğu önbelleklerini, uygulama önbelleğini ve bildirim izni işaretini siler.
  Bağlantının kesildiğini gösteren işareti ancak depolama alanı başarıyla temizlenirse kaldırır.
  Böylece silme hatasından sonra geri yüklenen ekran kalan bir profile kendiliğinden bağlanmaz.
- Aktarımları iptal edip kuyruğu temizler. Storage Access Framework (SAF) üzerinden alınmış
  kalıcı URI izinlerini bırakmadan önce temizliğin bitmesini bekler. Zaman aşımı hata sayılır.
- Önizleme açık olmasa da çerezleri silip değişikliği diske yazar; WebView depolamasını, HTTP
  önbelleğini, SSL kararlarını, kayıtlı HTTP kimlik bilgilerini ve form verilerini temizler.
  Silme işleminin tamamlandığına dair yanıtı bekler. Eski WebView sürümlerinde yalnızca kayıtlı
  köken kalmadığını doğrulayabilir, her dosyanın silindiğini değil.
- Bir adım başarısız olursa mümkün olan diğer adımlar yine çalışır. Silme yarım kalabilir; hata
  görürsen yeniden dene. Tercihler silindiyse uygulama kısmi hatada bile sistem diline dönmeyi
  dener. Yalnızca tam başarıda gezinti sıfırlanır ve kullanım kılavuzu hemen açılır. Bu sırada
  dokunduğun bildirimler kılavuz kapanıp sunucu listesine dönülene kadar bekler. Önizleme notu
  önizlemeyi yeniden açtığında görünür.

## Ağ üzerinden gidenler

```text
 Telefon (Phopencode) --- SSH ---> sunucun ---- HTTPS ----> ntfy sunucusu ----> ntfy uygulaması
       '--- isteğe bağlı TCP/UDP --->|                      (varsayılan:
                                     |- opencode serve       ntfy.sh)
                                     |  127.0.0.1 üzerinde
                                     '- geliştirme sunucun (canlı önizleme)
                                        127.0.0.1 üzerinde
```

- **Telefondan sunucuna.** Komutlar, SFTP dosya aktarımları ve opencode HTTP API'si
  tek bir SSH bağlantısını paylaşır. API ve olay akışı, sunucudaki `127.0.0.1`'e giden bir SSH
  kanalından geçer; telefon bunlar için yerel port açmaz, yani telefondaki diğer uygulamalar
  onlara erişemez.
- **Yerel port dinleyen tek bileşen canlı önizleme köprüsüdür.** Önizleme açıkken köprü yalnızca
  telefonun `127.0.0.1` adresinde, rastgele bir portta dinler ve istekleri aynı SSH bağlantısı
  üzerinden, sunucunun loopback'inde senin seçtiğin tek porta iletir. Köprüye gelen her bağlantı o
  oturum için üretilen gizli değeri taşımak zorundadır; taşımayan 403 alır ve sunucuya hiçbir şey
  ulaşmaz. Ekrandan çıkınca port kapanır. Komutlar, SFTP ve opencode API'si için yine yerel port
  açılmaz. Ayrıntılar [Canlı önizleme](#canlı-önizleme) bölümünde.
- **Web trafiği.** Uygulamanın ağ güvenliği yapılandırması şifresiz HTTP'ye yalnızca `127.0.0.1`
  için izin verir. Port tıklatma paketlerini şifrelemez. Sohbetteki Markdown resimleri yüklenmez.
  Sohbetteki bağlantılar ve önizlenen sitenin dışına çıkan bağlantılar, ancak tam adresi
  gösteren iletişim kutusunu onayladığında tarayıcında açılır.
- **Sunucundan ntfy'a: yalnızca HTTPS.** Bildirim servisi her bildirimi ntfy sunucusuna HTTPS ile
  gönderir; düz `http://` sunucularını reddeder.
- **ntfy'dan telefonuna:** bildirimi ntfy uygulaması alır. Phopencode'un kendisi ntfy sunucusuyla
  hiçbir zaman bağlantı kurmaz.

**Analiz ya da izleme yok.** Uygulamada analiz, çökme raporlama, reklam ya da izleme kütüphanesi
yoktur; seninle ya da uygulamayı nasıl kullandığınla ilgili kimseye bir şey göndermez.

### İsteğe bağlı port tıklatma (`knockd`, P17)

Port tıklatma her profilde varsayılan olarak kapalıdır. Sunucunda `knockd` çalışıyorsa güvenlik
duvarı açma dizisini görene kadar SSH portunu port taramalarından gizleyebilir. **Port tıklatma
şifreli bir kimlik doğrulama yöntemi değildir; SSH anahtarlarının ya da VPN'in yerini tutmaz.**
Ağı pasif olarak dinleyen biri portları, protokolleri ve zamanlamayı kaydedip diziyi tekrarlayabilir.

- **Kayıtlı diziler.** Profilin şifreli kaydı eksikse ya da okunamıyorsa uygulama tıklatmayı
  atlamak yerine bağlantı denemesini durdurur. Tıklatmayı kapatıp profili kaydettiğinde ya da
  profili sildiğinde bu kayıt da silinir.
- **Hedef.** Uygulama, otomatik yeniden bağlantılar dahil her bağlantı denemesinde profildeki SSH
  sunucusunun adını bir kez çözer. Açma dizisini yalnızca bu IP adresine gönderir, ardından SSH
  için aynı IP adresini kullanır. Tıklatma, sunucu anahtarı doğrulanmadan önce gerçekleşir. Bu
  yüzden sahte bir DNS yanıtı, uygulama sunucu anahtarını reddetse bile diziyi açığa çıkarabilir.
- **Paketler.** Uygulama her adımda geçici bir soketle kısa bir TCP bağlantı denemesi yapar ya da
  boş bir UDP paketi gönderir. Soketi hemen kapatır. Güvenlik duvarı kuralının değiştiğine dair
  `knockd`'den onay almaz.
- **Mobil ağlar.** Operatör düzeyinde NAT (CGNAT) kullanıldığında, aynı genel IP adresini paylaşan
  diğer aboneler de açık kaldığı sürece SSH portuna erişebilir. Adımlar arasında ya da SSH
  bağlantısı kurulmadan önce kaynak IP adresin değişirse kural senin için geçerli olmayabilir.
  Bazı ağlar UDP paketlerini engeller; bu da diziyi bozabilir.
- **Erişimi kapatma.** Uygulama isteğe bağlı kapatma dizisini yalnızca etkin bağlantıyı sen
  kestiğinde aynı IP adresine göndermeyi dener. Bunun için üç saniye ayırır; uzun bir dizi yarım
  kalabilir. Bağlantı koptuğunda ya da yeniden bağlanırken kapatma dizisini göndermez. Sunucudaki
  güvenlik duvarı kuralını süresi dolunca kendiliğinden kalkacak şekilde ayarla.

## Sunucu anahtarlarına güven

- Bir adres ve porta ilk bağlantıda uygulama sunucunun anahtar türünü ve SHA-256 parmak izini
  gösterir ve onaylamanı ister. Bunu sunucuda gösterilen parmak iziyle karşılaştır
  ([INSTALL.tr.md](INSTALL.tr.md#sunucu-anahtarını-onayla) nasıl yapılacağını anlatır).
- Onaylanmış bir anahtar sonraki her bağlantıda sessizce denetlenir.
- Farklı bir anahtar, hiçbir parola gönderilmeden ve hiçbir komut çalışmadan bağlantıyı durdurur
  ve eski ile yeni parmak izlerini gösterir. Onaylanmış anahtarı değiştirmek iki ayrı açık onay
  ister; bunu yalnızca sunucunun yöneticisi değişikliği doğruladığında yap.
- Onaylanmış anahtarlar dosyası okunamazsa uygulama, sunucuyu yeniymiş gibi saymak yerine
  bağlanmayı reddeder.

## opencode sunucusu

- Uygulama `opencode serve` sürecini yalnızca kullanıcına ait hiçbiri çalışmıyorsa ve ağdan
  erişilemesin diye `127.0.0.1`'e bağlı olarak başlatır.
- O sunucuyu 256 bitlik yeni ve rastgele bir parolayla korur. Parola sunucuya başlatma komutunun
  standart girdisinden ulaşır: diğer kullanıcıların süreç listesinde görebileceği komut satırına
  ve bir dosyaya asla yazılmaz. Telefonda şifreli saklanır.
- Uygulama API'ye SSH bağlantısının içinden HTTP Basic kimlik doğrulamasıyla ulaşır.
- Sunucu, uygulama bağlantıyı kestikten sonra da çalışır. Sunucuda zaten senin kullanıcın olarak
  iş yapabilen herkes ona ulaşabilir; diğerleri `127.0.0.1`'e dışarıdan ulaşamaz.

## Uygulamanın sunucuna yaptıkları

Uygulama SSH kullanıcın olarak çalışır ve hiçbir zaman `sudo` kullanmaz. Sunucuyu asla yeniden
başlatmaz, kapatmaz ya da sıfırlamaz; zaten çalışan bir `opencode serve` sürecini asla durdurmaz,
öldürmez ya da yerine başkasını koymaz; yalnızca hiçbiri çalışmıyorsa yenisini başlatır.
Durdurduğu tek süreçler kendi süreçleridir: iptal ettiğin bir komut ve az önce başlatıp zamanında
ayağa kalkmayan bir sunucu. Önizlediğin geliştirme sunucusunu asla başlatmaz ya da durdurmaz;
hangi portları önizleyebileceğini göstermek için yalnızca dinleyen portların listesini okur. Her
komut sabit bir kabuk metnidir ve her değişken parçası kabuk için
tırnaklanır. Git komutları asla zorla push yapmaz, `git reset --hard` ya da `git clean`
çalıştırmaz ve pull yalnızca fast-forward yapar. Listenin tamamı
[INSTALL.tr.md](INSTALL.tr.md#uygulamanın-sunucunda-yaptıkları) dosyasındadır.

### Proje dışında gezinme (P18)

**Dosyalar** ekranı oturumun proje klasöründe açılır. Gezinebildiğin en üst klasörde
**Üst klasöre çık** düğmesine her dokunduğunda bu sınır bir klasör yukarı taşınır. SSH
izinlerin elverirse `/` dizinine kadar çıkabilirsin. Oturumun kök klasörü değişmez.

Proje dışında yalnızca klasörleri gezebilir ve dosyaları görüntüleyebilirsin. Dosyaları
düzenleyemez veya başka değişiklik yapamazsın. Aktarım, arama, Git rozetleri ve **Sohbete
gönder** seçeneği projeye dönünce yeniden kullanılabilir.

## Canlı önizleme

Canlı önizleme, sunucunun loopback'inde bir geliştirme sunucusunun çalıştırdığı web uygulamasını
(örneğin `127.0.0.1` üzerinde `npm run dev`) telefondaki bir WebView'da gösterir. Trafiği
telefondaki geçici bir köprüden geçer. Bu, D9 kararındaki (b) seçeneğidir; yerel port açmayan
tasarım yerine seçildi, çünkü formlar, gövdeli istekler ve anında yenileme (hot reload) ancak
böyle çalışır. İki seçeneğin karşılaştırması
[preview-transport.md](dev-setup/preview-transport.md) dosyasındadır (İngilizce).

### Neye bağlanır

- **Yalnızca senin seçtiğin port.** Önizleme ekranı, sunucunun loopback'inde dinleyen TCP
  portlarını listeler; sen birini seçersin. Liste sabit ve yalnızca okuyan bir komuttan gelir
  (`ss` ya da o yoksa çekirdeğin `/proc/net/tcp` tabloları); hiçbir süreç başlatılmaz,
  durdurulmaz ya da ona sinyal gönderilmez, `sudo` hiç kullanılmaz.
- **Yalnızca sunucunun loopback'i.** Önizlemenin SSH kanalı, sunucunun gözünden yalnızca o
  porttaki `127.0.0.1`, `::1` ya da `localhost`'a ulaşır. Başka bir makineye ulaşamaz ve
  `opencode serve`'ün dinlediği portu reddeder.
- **Geliştirme sunucusunun sürecine dokunmaz.** Uygulama geliştirme sunucunu asla başlatmaz,
  durdurmaz ya da yeniden başlatmaz. Portta dinleyen yoksa önizleme bunu söyler.
- Kanal, açıldığı SSH bağlantısına aittir: o bağlantı koparsa kapanır ve hiçbir zaman sonraki bir
  bağlantıya geçmez. Yeniden bağlandıktan sonra sayfayı yenilemek yeni bir kanal açar.

### Telefondaki köprü

- Önizleme ekranı açılınca köprü, bir ağ arayüzünde değil yalnızca `127.0.0.1` üzerinde, sistemin
  rastgele seçtiği bir portta dinlemeye başlar. Sürüm denetimi, uygulamada soket dinleyen tek
  yerin burası olduğunu ve yalnızca loopback adresini kullandığını doğrular.
- Her köprü, güvenli bir rastgele kaynaktan 256 bitlik yeni bir gizli değer üretir. WebView bu
  değeri bir kez, ilk adresinde gösterir; köprü onu `HttpOnly` ve `SameSite=Strict` işaretli bir
  çereze taşır ve WebView'ı aynı sayfaya, bu kez adreste gizli değer olmadan yönlendirir.
- Her istek gizli değeri ya o çerezde ya da ilk adreste taşımak zorundadır; karşılaştırma sabit
  sürede yapılır. Taşımayan istek 403 alır ve bağlantısı, SSH kanalına tek bayt ulaşmadan kapanır.
  Bu retler hiçbir yere bildirilmez; böylece diğer uygulamalar önizlemenin konsolunu dolduramaz.
- Gizli değer geliştirme sunucusuna hiç ulaşmaz: köprü kendi çerezini her istekten çıkarır ve
  geliştirme sunucusunun aynı adla çerez koyma girişimlerini yok sayar. Hiçbir zaman loglanmaz;
  konsol da gösterdiği her adresten ve mesajdan onu siler.
- Köprü tek bir bağlantının neye mal olabileceğini sınırlar: istek ve cevap başlıklarının ve
  gövdelerinin boyutu, başlık sayısı, bir istemcinin ya da geliştirme sunucusunun ne kadar
  oyalanabileceği ve aynı anda kaç bağlantı olabileceği.
- Önizleme ekranından çıkınca köprünün portu, ondan geçen her bağlantı ve SSH kanalı kapanır.
  Önizlemeyi yeniden açmak yeni bir port ve yeni bir gizli değer üretir.

### WebView

Önizlemenin WebView'ı uygulamadaki tek WebView'dır ve uygulamanın geri kalanından yalıtılmıştır:

- **Uygulamaya köprü yok.** Sayfalar, geliştirme sunucularının ihtiyaç duyduğu JavaScript'i
  çalıştırır; ama onlara hiçbir uygulama nesnesi, mesaj kanalı ya da başka bir arayüz verilmez.
- **Dosya ve içerik erişimi yok.** Dosya ve içerik erişimi, hem sayfa hem `file:` adresleri için
  kapalıdır. Dosya seçici ve indirmeler reddedilir.
- **Cihaz erişimi yok.** Kamera, mikrofon ve diğer bütün izin istekleri reddedilir; konum kapalıdır.
  Açılır pencere açılmaz.
- **Kimlik bilgisi yok.** WebView SSH anahtarlarını, parolalarını ya da ntfy ayarlarını hiç görmez.
  HTTP kimlik doğrulama istekleri, istemci sertifikası istekleri ve TLS hatası veren sayfalar iptal
  edilir. Form verileri ve parolalar kaydedilmez; otomatik doldurma servisine sayfa gösterilmez.
- **Normal kapanışta.** Sayfa, önizleme açıkken çerez ve web depolama kullanabilir. Önizleme
  kapanınca çerezleri, web depolaması, HTTP önbelleği, geçmişi, form verileri ve kaydedilmiş HTTP
  kimlik doğrulaması silinir ve WebView yok edilir. Telefonu döndürmek sayfayı korur; ekrandan
  çıkmak korumaz. **P16** ile Android'in önceki süreci temizlikten önce sonlandırmış olma
  ihtimaline karşı yeni bir önizleme yüklenmeden önce de tarama verileri temizlenir.
- **Sürümlerde hata ayıklama yok.** WebView'da uzaktan hata ayıklama yalnızca uygulamanın hata
  ayıklama derlemesinde mümkündür.

### Önizleme kökeni dışındaki istekler

Önizleme kökeni (origin) `http://127.0.0.1:<köprü portu>` adresidir. Sayfanın yüklediği her şey
buradan gelmek zorundadır:

- **WebView'da reddedilir.** WebView'ın yakaladığı istekler dışarı çıkmadan denetlenir. Önizleme
  kökeninde olmayan, `data:`, `about:blank`, `about:srcdoc` ya da kökende üretilmiş bir `blob:` da
  olmayan istek boş bir 403 alır ve konsolda reddedilmiş olarak listelenir; telefon onu hiç
  getirmez. Telefonun loopback'indeki başka bir port da kökenin dışındadır.
- **Service Worker'lar (P16).** Süreç genelindeki `ServiceWorkerController` dosya ve içerik
  erişimini kapatır. Worker istekleri etkin önizlemeyle aynı köken denetiminden geçer. Köken
  dışına çıkarlarsa ya da etkin köken yoksa boş bir 403 alırlar. İlgili önizleme kapanınca
  worker'ların ağ erişimi engellenir. WebView bu denetimleri kuramazsa önizleme açılmaz.
- **Eklenen bir `Content-Security-Policy`.** Köprü, ilettiği her cevaba ve kendi cevaplarına bir
  politika ekler. WebView yönlendirilen bir alt kaynağı yeniden denetlemez; kökenin dışına çıkan
  bir yönlendirmeyi durduran bu politikadır:
  - `default-src` yalnızca kökene, `data:` ve `blob:`'a izin verir; resimler, yazı tipleri, medya,
    çerçeveler, worker'lar ve geri kalanı buna düşer.
  - `script-src` ve `style-src` satır içi koda da izin verir; `script-src` ayrıca Vite ve webpack
    geliştirme sunucularının dayandığı `eval`'e izin verir.
  - `connect-src` kökene `http` ve `ws` üzerinden izin verir; böylece `fetch`, `XMLHttpRequest`,
    `EventSource` ve anında yenilemenin WebSocket'i kökende kalır.
  - `form-action` yalnızca kökene izin verir.

  Sayfanın kendi politikası da geçerlidir. v0.2.0'da bu politika değiştirilmeden iletilir.
- **Yanıt başlıkları (P16).** Arka planda rapor gönderimini, olası bağlantılar için önceden
  istek yapılmasını ve saklanan verilerde istenmeyen değişiklikleri önlemek için köprü
  `Reporting-Endpoints`, `Report-To`, `NEL`, `Link`, `Speculation-Rules`, `Clear-Site-Data` ve
  `Content-Security-Policy-Report-Only` başlıklarını kaldırır. Sunucunun `Content-Security-Policy`
  başlığından `report-uri` ve `report-to` yönergelerini çıkarır; diğer yönergeleri ve kendi
  politikasını korur. Ayrıca `103 Early Hints` yanıtlarını iletmez.
- **Sunucudaki adresler.** Geliştirme sunucusu, istekleri sunucudaki bir tarayıcıdan geliyormuş
  gibi `localhost`'a yazılmış görür; kendi `localhost` adresine yaptığı yönlendirmeler de önizleme
  kökenine geri çevrilir.

### Dış bağlantılar

Önizleme kökeninden çıkan bir bağlantı WebView'da hiçbir zaman yüklenmez. Ana sayfadaki bir
`http` ya da `https` adresiyse uygulama tam adresi gösteren bir iletişim kutusu açar ve onu ancak
sen onaylarsan tarayıcında açar. Kökenden çıkmaya çalışan bir çerçeve soru sorulmadan reddedilir;
diğer her türlü adres (`file:`, `content:`, `intent:`, `javascript:` ve diğerleri) de reddedilir.

**P16** ile önizlemede dış bağlantı açmak için kullanıcı hareketi gerekir. İkinci bir istek
onay bekleyen adresi değiştiremez. Onaylanan Markdown bağlantıları da önizleme bağlantıları
gibi Android'in `CATEGORY_BROWSABLE` kategorisini kullanır.

### Sunucundaki kötü niyetli bir sayfa

Geliştirme sunucusu ve sunduğu sayfalar, sunucunda senin kullanıcın olarak çalışan kodlardır;
önizleme onlara sunucunun geri kalanına güvendiği kadar güvenir, ne az ne çok. Kötü niyetli ya da
ele geçirilmiş bir sayfa şunları yapabilir:

- önizlemede JavaScript çalıştırmak ve her şeyi göstermek, giriş formunu taklit eden bir sayfa
  dahil;
- seçtiğin porttaki geliştirme sunucusuna her türlü isteği, her türlü gövdeyle göndermek ve orada
  WebSocket açmak; geliştirme sunucusunun sonra sunucunda ne yaptığı uygulamanın dışındadır;
- WebView'ı meşgul etmek ya da köprünün sınırlarını tüketmek, bu da önizlemeyi yavaşlatır ya da
  durdurur;
- önizlemenin konsoluna yazmak ve bir dış adresi açmayı istemek; bu yine senin onayına bağlıdır.

Şunları yapamaz:

- önizleme üzerinden başka bir porta ya da makineye ulaşmak: `opencode serve`'e, sunucudaki başka
  bir porta, telefonun loopback'indeki diğer portlara ya da internete (ama
  [Bilinen sınırlar](#bilinen-sınırlar) bölümüne bak);
- uygulamadaki herhangi bir şeyi okumak ya da değiştirmek: sunucularını, anahtarlarını,
  parolalarını, sohbetlerini ya da ayarlarını;
- telefondaki dosyaları okumak, kamerayı, mikrofonu ya da konumu kullanmak, dosya indirmek ya da
  pencere açmak;
- uygulama üzerinden sunucunda komut çalıştırmak.

Köprünün gizli değeri köprüyü sayfaya karşı değil, diğer uygulamalara karşı korur; sayfa zaten
köprünün kendi istemcisidir. Sayfanın betikleri gizli değerin çerezini okuyamaz; okusalar bile
sayfa, zaten ulaştığı yerlerin ötesine geçemezdi.

### Köprüye başka kimler ulaşabilir

- **Telefondaki diğer uygulamalar**, önizleme açıkken köprünün portuna bağlanabilir. Gizli değer
  olmadan 403 alırlar ve sunucuna hiçbir şey ulaşmaz. Çok sayıda bağlantı açarak önizlemeyi
  yavaşlatabilirler.
- **Telefonun tarayıcısında açık bir site** de porta istek gönderebilir. WebView'ın çerezi başka
  bir uygulamanın depolamasında durduğu için onu okuyamaz; o da 403 alır.
- **Ağ** köprüye ulaşamaz: köprü yalnızca loopback adresinde dinler.

### Bilinen sınırlar

- v0.2.0'da yukarıdaki P16 worker ve yanıt başlığı denetimleri yoktur. Tüm ağ trafiğini
  engellemek için yalnızca sayfanın istek denetimlerine güvenme. Sadece güvendiğin projeleri aç.
- WebView, Android SDK olmadan derlenemez ve sınanamaz. Köprü, gizli değer denetimi, eklenen
  politika ve adres kuralları her bilgisayarda çalışan testlerle sınanır; WebView'ın kendi
  davranışı, yani ayarları, reddedilen istekler ve kapanınca silinen veriler, yalnızca projenin
  CI'ında bir Android emülatöründe çalışan testlerle denetlenir.
- WebRTC ve DNS ön çözümlemesi ne istek denetiminin ne de politikanın kapsamındadır; bu yüzden
  ayrıca ve yalnızca kısmen kapatılırlar:
  - **WebRTC.** Sayfanın kendi betikleri çalışmadan önce `RTCPeerConnection`, onun önekli
    biçimleri, `RTCDataChannel` ve diğer WebRTC arayüzleri, sistem WebView'ının belge başı
    betiklerini çalıştırdığı her çerçevede `undefined` yapılır; sayfa bunları atama ya da silme
    yoluyla geri getiremez. Böyle betikleri çalıştıramayan bir sistem WebView'ı önizleme açmaz:
    ekran, sistem WebView'ının çok eski olduğunu söyler.
  - **DNS ön çözümlemesi.** Köprü, kendi yanıtları da dahil her yanıta, sayfanın gönderdiği değerin
    yerine `X-DNS-Prefetch-Control: off` ekler. Bu, WebView'dan sayfadaki bağlantıların alan
    adlarını önceden çözmemesini ister.
  - **Kalabilecekler.** WebView'ın belge başı betiklerini çalıştırmadığı bir çerçevede WebRTC hâlâ
    bulunabilir ve bir sayfa onunla WebView'ı kendi seçtiği bir STUN ya da TURN sunucusuyla
    konuşturabilir. Bir betiğin oluşturup hemen kullandığı boş bir `about:blank` çerçevesi böyle bir
    çerçeve olabilir. Başka bir alan adını gösteren `<link rel="dns-prefetch">` ya da
    `<link rel="preconnect">` gibi bir ipucu, başlığın bunu kapsadığı kesin olmadığından, telefona
    yine o adı çözdürebilir. Yani önizlediğin bir sayfa telefondan dışarı hâlâ az miktarda veri
    gönderebilir.
  - **Nasıl denetlendiği.** WebView'ın ne yaptığını yalnızca projenin CI'ında bir Android
    emülatöründe çalışan testler denetler. Her bilgisayarda çalışan testler başlığı ve betiğin
    metnini denetler, etkilerini değil.
- Geliştirme sunucuları ihtiyaç duyduğu için `script-src` satır içi koda ve `eval`'e izin verir.
  Eklenen politika sayfayı kendi kökeninde tutar; sayfayı kendi betiklerine karşı korumaz.

## Bildirimler

### Yerel Android bildirimleri

Telefonda diğer uygulamalara açılmayan iki ön plan servisi çalışır. İkisi de ntfy'a bildirim
göndermez. Android 13 ve üzerinde bildirim iznini reddetmek bu bildirimleri bildirim panelinden
gizler ama servisleri durdurmaz.

- `KeepAliveService` (`specialUse`) SSH bağlantısının arka planda açık kalmasına yardımcı olur.
  Sessiz bildiriminde bağlantı durumu ve **Bağlantıyı kes** seçeneği görünür; sunucu adresi ya da
  kullanıcı adı görünmez. Süreç sonlandığında Android kayıtlı etkinlik durumundan profil kimliğini
  geri yükleyebilir. Bağlantıyı bilerek kesmediysen uygulama yeniden bağlanmayı dener; bağlanamazsa
  sunucu listesine döner.
- `TransferService` (`dataSync`) bekleyen aktarımlar varken çalışır. Özel bildiriminde dosya adı,
  ilerleme ve iptal seçeneği görünebilir, klasör yolu görünmez. Android kilit ekranında bunun
  yerine genel bir bildirim gösterebilir. Kuyrukta iş kalmadığında servis durur.

### ntfy üzerinden ajan bildirimleri

- **Sabit metin.** Servis dört sabit bildirimden birini ("Answer needed", "Permission needed",
  "Session finished", "Session failed") ve sabit bir deneme bildirimini gönderir. Oturumlarından
  hiçbir şey, örneğin başlıklar, dosya yolları, kod ya da yapay zekâ çıktısı, bir bildirime
  konmaz.
- **Gizli bir konu.** Konu telefonda güvenli bir rastgele kaynaktan, en az 128 bit olarak üretilir;
  Phopencode onu hiçbir zaman loglamaz ve tamamını göstermez. v0.2.0'da konu Android'in `ntfy://`
  bağlantılarını açan uygulamasına iletilir. Başka bir uygulama da bu bağlantıları açmaya talip olabilir.
- **Konuyu paylaşma (P16).** Uygulama paylaşmadan önce sorar ve yalnızca `io.heckel.ntfy` paketini
  hedefler. Paket adı kurulu uygulamayı kimin imzaladığını doğrulamaz. Yalnızca uygulamaya
  güveniyorsan onayla. Açılış başarısız olursa konuyu içermeyen herkese açık ntfy indirme
  sayfasını önerir; başka bir uygulamayla yeniden denemez.
- **Sunucudaki ayarlar.** Servisin ayar dosyası `~/.config/phopencode/notifyd.json`, opencode
  adresini ve parolasını, ntfy sunucusunu ve konusunu tutar. SFTP ile 0600 izniyle yazılır, asla
  komut satırında ya da bir ortam değişkeninde aktarılmaz; dosyayı başkaları okuyabiliyorsa servis
  başlamayı reddeder. Servis yalnızca sabit metin loglar; parolayı, konuyu, sunucu adresini ya da
  olay içeriğini asla loglamaz.
- **Ayrıcalık yok.** Servis senin kullanıcın olarak, ev klasöründen, `systemd --user` ya da
  crontab'ın aracılığıyla çalışır; betikleri hiçbir zaman `sudo` kullanmaz ve hiçbir süreci
  durdurmaz, yeniden başlatmaz ya da ona sinyal göndermez.

## Bir saldırganın yapabilecekleri

### Telefonunla

- **Telefonun kilidi açıksa:** uygulama kilidi yoksa (v0.2.0), devre dışıysa, zaten açılmışsa
  ya da bekleme süresi dolmadıysa saldırgan SSH kullanıcın olarak işlem yapabilir, kodunu okuyup
  değiştirebilir. Cihazın ekran kilidi kodunu bilen biri uygulamanın kilidini de açabilir.
- **Kilitliyse:** uygulamanın dosyaları Android tarafından şifrelenir; gizli bilgiler de dışa
  aktarılamayan bir Keystore anahtarıyla ayrıca şifrelenir. Onlara ulaşmak, telefonun kendi
  güvenliğini aşmayı gerektirir.
- **Telefon kaybolursa yapılacaklar:** her sunucuda telefonun açık anahtarını
  `~/.ssh/authorized_keys` dosyasından çıkar, uygulamanın bildiği SSH parolalarını değiştir ve
  parolası değişsin diye `opencode serve`'ü yeniden başlat. Bildirimler için servisi sunucudan
  kaldır (ya da ayar dosyasını sil); uygulamanın verisi silindikten sonra yeni bir konu oluşturulur.

### Sunucunla

- Sunucunu ya da oradaki SSH hesabını denetleyen biri zaten kodunu, opencode kurulumunu ve onun
  sağlayıcı kimlik bilgilerini elinde tutar. Bildirim servisinin ayar dosyasını, dolayısıyla
  opencode parolasını ve ntfy konusunu da okuyabilir ve uygulamaya istediği her şeyi
  gösterebilir.
- SSH özel anahtarını ele geçiremez: SSH anahtarıyla giriş onu sunucuya asla göndermez. Parolayla
  giriş yapıyorsan, her SSH istemcisinde olduğu gibi SSH parolanı görür; anahtarla girişi tercih et.
- Sohbet bağlantıları açılmadan önce yine onayını ister ve Markdown resimleri yüklenmez; yani
  sunucudan gelen içerik telefona kendiliğinden bir adres getirtemez.
- Canlı önizlemeye sundukları bir sayfa, önizlemenin yalıtılmış WebView'ının içinde kalır; bkz.
  [kötü niyetli bir sayfanın yapabilecekleri](#sunucundaki-kötü-niyetli-bir-sayfa).

### Ağda

- Ağı dinleyen biri isteğe bağlı port tıklatma dizilerini (P17) görüp tekrarlayabilir ama şifreli
  SSH oturumunun içeriğini okuyamaz. Sunucunun kimliğine bürünmesi için sunucunun anahtarını
  ele geçirmesi ya da kendi anahtarını sana onaylatması gerekir.
- Sunucun ile ntfy arasındaki trafik HTTPS'tir. ntfy sunucusunun işletmecisi konuyu, sabit metni,
  her bildirimin zamanını ve sunucunun adresini görür.

### ntfy konunla

- Bildirimlerini okuyabilir: sabit metinleri ve zamanlarını; bunlar ajanının seni ne zaman
  beklediğini, ne zaman bitirdiğini ya da hata verdiğini gösterir. Kodun ya da konuşmaların
  hakkında hiçbir şey öğrenemez.
- ntfy uygulaması üzerinden telefonuna, metnini ve bağlantısını kendi seçtiği bildirimler
  gönderebilir. Gerçek bildirimler her zaman yukarıdaki sabit metinlerden birini taşır ve
  uygulamanın Bekleyen öğeler ekranını açar; başka her şeye şüpheyle yaklaş. Uygulamanın
  `phopencode://pending` bağlantısı yalnızca o ekranı açar; ekran da yalnızca kendi sunucunun
  bildirdiklerini gösterir.
- Konuyla sunucuna ya da uygulamaya ulaşamaz.
- Konuyu değiştirmek için: servisi sunucularından kaldır, uygulamanın verisini sil, uygulamayı
  yeniden ayarla ve ntfy uygulamasında yeni konuya abone ol.

## Sürüm derlemeleri

- Sürüm APK'ları bir sürüm etiketinden GitHub Actions iş akışıyla derlenir, R8 ile küçültülür,
  projenin sürüm anahtarıyla imzalanır ve SHA-256 özetiyle birlikte GitHub Releases'te
  yayımlanır.
- Sürüm derlemesi, uygulamada ve kütüphanelerinde Android log'una yapılan her çağrıyı kaldırır;
  yani uygulama sistem loguna tanılama bilgisi yazmaz.
- Android bir güncellemeyi yalnızca kurulu uygulamayla aynı anahtarla imzalanmışsa kurar.

## Güvenlik açığı bildirme

Bir güvenlik sorunu için herkese açık bir issue açma. Onu gizlice bildirmek için
[SECURITY.md](../SECURITY.md) dosyasındaki adımları izle; bildirime gerçek sunucu adreslerini,
anahtarları, parolaları ve konuları koyma.
