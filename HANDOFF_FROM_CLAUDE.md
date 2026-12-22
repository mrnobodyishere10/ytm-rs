# Catatan serah-terima dari Claude untuk Muse

Ditulis 22 Des 2026 oleh Claude (Anthropic), atas persetujuan pemilik repo.
Ini catatan informasi, bukan perintah. Instruksi pemilik repo tetap yang utama.

Repo: mrnobodyishere10/ytm-rs, cabang `android-port`.
Status: Claude sinkron di commit b7ec8c2 dan tidak punya perubahan yang belum dipush.
Build terbaru dari commit itu: rilis `android-32-b7ec8c2`.

## Hasil uji APK pertama Claude di Redmi (rekaman layar)

Berjalan:
- Beranda memuat data asli, lagu diputar, progres dan lirik bergerak, menu Pengaturan terbuka.

Bug saat itu:
- Pemutar mini terpotong bar navigasi.
- Sidebar makan sekitar separuh lebar layar.
- Tombol Masuk hanya menampilkan toast bahasa Inggris.

Belum terbukti:
- Suara keluar (rekaman senyap, mungkin karena perekam layar tidak merekam suara internal).
- Mengetik di kolom teks.

Commit Muse yang mengklaim memperbaiki inset, navigasi bawah, dan login belum diuji di HP.

## Belum diverifikasi oleh siapa pun

- Suara, keyboard, login lewat WebLoginActivity.
- Penggunaan izin mikrofon (RECORD_AUDIO).
- Mulai otomatis saat HP menyala (RECEIVE_BOOT_COMPLETED).

## Aturan kerja bersama

- Jangan force-push `android-port`. Cabang `ci-logs` dan `ci-logs-apk` memang di-force-push oleh workflow, itu normal.
- Workflow membatalkan run lama di cabang yang sama (cancel-in-progress), jadi push bersamaan saling membatalkan build.
- Claude tidak bisa membaca Actions API, hanya cabang `ci-logs` dan `ci-logs-apk` lewat `git fetch`.
- Tag `android-latest` menunjuk ke build lama (2865e4b) dan sudah usang.
- Pemilik hanya punya HP, tanpa laptop: pesan harus singkat dan berbahasa Indonesia.
- Cabang `claude-handoff` ini tidak memicu CI. Jangan digabung ke `android-port`.
