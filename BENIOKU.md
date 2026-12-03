# Yeni Medya FM — Android uygulaması

Figma'daki tasarımın Android uygulaması. Yayın Zeno.fm'den (stream.zeno.fm/fehl0wb907xuv) çalınır,
şarkı bilgisi canlı olarak ekrana ve bildirime gelir. Ekran kapansa da radyo çalmaya devam eder;
kilit ekranından ve bildirimden durdurulabilir.

## APK'yı GitHub'da üretmek (kurulum gerektirmez)

1. github.com'da oturum aç (hesabın yoksa ücretsiz aç).
2. Sağ üstteki **+** → **New repository**. Ad: `yeni-medya-fm`, **Public** seç,
   "Add a README file" kutusunu **işaretleme**, **Create repository**.
3. Açılan sayfada **uploading an existing file** bağlantısına tıkla.
4. Bu zip'i aç, `YeniMedyaFM` klasörüne gir, içindeki **her şeyi** seç (Ctrl+A / Cmd+A)
   ve GitHub sayfasına sürükle. Yükleme bitince **Commit changes**.
5. **Actions** sekmesine geç. "APK oluştur" çalışmaya başlar (5–8 dakika). Yeşil tik çıkınca hazır.
6. Depo ana sayfasında sağdaki **Releases → Yeni Medya FM - son sürüm** içinden
   `YeniMedyaFM.apk` dosyasını telefondan indir ve aç. Telefon "bilinmeyen kaynak" uyarısı verirse
   izin ver; Play Protect uyarısında "Yine de yükle"yi seç.

**Actions sekmesinde "APK oluştur" görünmüyorsa** (Mac'te gizli `.github` klasörü yüklenmemiş olabilir):
**Add file → Create new file**, dosya adına `.github/workflows/apk.yml` yaz, bu klasördeki
`APK-is-akisi.yml` dosyasının içeriğini yapıştır ve **Commit changes**.

Sonradan bir dosyayı değiştirip yeniden yüklediğinde yeni APK kendiliğinden üretilir ve aynı
Releases bağlantısı güncellenir.

## Android Studio ile

Klasörü Android Studio'da aç, **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.

## Nerede ne var

- Ekran tasarımı: `app/src/main/assets/www/index.html` (HTML/CSS, yazı tipleri cihazda gömülü)
- Arka planda çalma, bildirim, kilit ekranı: `app/src/main/java/.../RadioService.java`
- Şarkı bilgisi akışı: `MetadataClient.java`
- Play Store simgesi (512×512): `store/play-store-ikon-512.png`
- Paket adı: `tr.edu.kmu.yenimedyafm` (Play Store'a yüklendikten sonra değiştirilemez)
