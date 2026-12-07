package it.mosoft.starprint.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * Repository impostazioni basato su SharedPreferences + file interno per il logo.
 *
 * - Stampante selezionata: nome, MAC, porta StarPRNT ("Bluetooth;", model, emulation)
 * - Logo header: bitmap salvato in filesDir/logo.png (576 px di larghezza max)
 */
class SettingsRepository(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "star_t300i_settings"
        private const val KEY_PRINTER_NAME = "printer_name"
        private const val KEY_PRINTER_MAC = "printer_mac"
        private const val KEY_PORT_NAME = "port_name"          // es. "Bluetooth;"
        private const val KEY_MODEL = "model"                  // es. "SM-T300i"
        private const val KEY_EMULATION = "emulation"           // es. "StarPRNT"

        /** v1.19: modalità di invio dati alla stampante.
         *  "progressive" (default) = streaming progressivo: ogni blocco viene
         *    generato e inviato subito, la stampa inizia quasi immediatamente.
         *  "overall" = streaming complessivo (v1.18): tutti i blocchi vengono
         *    generati prima dell'apertura della porta (avvio più lento ma
         *    trasmissione ininterrotta). */
        private const val KEY_STREAMING_MODE = "streaming_mode"
        private const val LOGO_FILE = "logo.png"
        private const val KEY_LOGO_IS_DEFAULT = "logo_is_default"
        // v1.13: logo header di default distribuito nell'APK (asset)
        private const val DEFAULT_LOGO_ASSET = "header_default.png"
        private const val LOGO_SEEDED_FLAG = "logo_seeded"          // legacy, non più usato per bloccare il seed
        // v1.16: rimozione ESPLICITA del logo da parte dell'utente: unico modo
        // per impedire il re-seed del default (prima bastava un flag scritto
        // per errore e il logo restava null permanentemente).
        private const val KEY_LOGO_USER_REMOVED = "logo_user_removed"

        /** Larghezza di stampa della SM-T300i con carta da 3 pollici */
        const val PRINT_WIDTH_DOTS = 576
    }

    data class PrinterInfo(
        val name: String,
        val macAddress: String,
        // NOTA: la porta Bluetooth dell'SDK StarIO si chiama "BT:", NON
        // "Bluetooth;" (quello è il formato di un'altra SDK). Con "Bluetooth;"
        // StarIOPort.getPort non riconosce il tipo di porta e fallisce sempre
        // con "Failed to open port".
        val portName: String = "BT:",
        val model: String = "SM-T300i",
        // FIX v1.6: la SM-T300i è una stampante termica portatile ESC/POS-like;
        // nel SDK Star il builder corretto è Emulation.EscPosMobile (usato dai
        // sample ufficiali per mC-Print/SM-T). I dialetti tentati in v1.2
        // (StarLine), v1.3 (StarGraphic) e v1.4/v1.5 (StarPRNT) NON sono
        // supportati dalla T300i → caratteri incomprensibili in stampa.
        val emulation: String = "EscPosMobile"
    )

    // ---------- Stampante ----------

    fun getSavedPrinter(): PrinterInfo? {
        val mac = prefs.getString(KEY_PRINTER_MAC, null) ?: return null
        val name = prefs.getString(KEY_PRINTER_NAME, mac) ?: mac
        // Migrazione: le versioni precedenti salvavano una porta errata
        // ("Bluetooth;" o "Bluetooth"), non riconosciuta dall'SDK StarIO.
        // Qualsiasi valore non valido viene normalizzato a "BT:".
        val storedPort = prefs.getString(KEY_PORT_NAME, "BT:") ?: "BT:"
        val portName = if (storedPort.startsWith("BT:", ignoreCase = true)) storedPort else "BT:"
        // Migrazione v1.6: le versioni precedenti salvavano via via "StarPRNT"
        // (v1.0/v1.4), "StarLine" (v1.2), "StarGraphic" (v1.3): nessuno di
        // questi dialetti e' supportato dalla SM-T300i, che e' una stampante
        // ESC/POS-like (nel SDK Star si usa Emulation.EscPosMobile). Tutti i
        // valori legacy vengono migrati a "EscPosMobile"; resta possibile
        // forzare StarPRNTL solo se esplicitamente selezionato.
        val storedEmu = prefs.getString(KEY_EMULATION, "EscPosMobile") ?: "EscPosMobile"
        val emulation = when (storedEmu) {
            "StarPRNTL", "EscPosMobile" -> storedEmu
            else -> "EscPosMobile"
        }
        return PrinterInfo(
            name = name,
            macAddress = mac,
            portName = portName,
            model = prefs.getString(KEY_MODEL, "SM-T300i") ?: "SM-T300i",
            emulation = emulation
        )
    }

    fun savePrinter(info: PrinterInfo) {
        prefs.edit()
            .putString(KEY_PRINTER_NAME, info.name)
            .putString(KEY_PRINTER_MAC, info.macAddress)
            .putString(KEY_PORT_NAME, info.portName)
            .putString(KEY_MODEL, info.model)
            .putString(KEY_EMULATION, info.emulation)
            .apply()
    }

    /** v1.19: "progressive" (default) oppure "overall". */
    fun getStreamingMode(): String =
        when (prefs.getString(KEY_STREAMING_MODE, "progressive")) {
            "overall" -> "overall"
            else -> "progressive"
        }

    fun setStreamingMode(mode: String) {
        val normalized = if (mode == "overall") "overall" else "progressive"
        prefs.edit().putString(KEY_STREAMING_MODE, normalized).apply()
    }

    fun clearPrinter() = prefs.edit()
        .remove(KEY_PRINTER_NAME).remove(KEY_PRINTER_MAC)
        .remove(KEY_PORT_NAME).remove(KEY_MODEL).remove(KEY_EMULATION)
        .apply()

    // ---------- Logo header ----------

    private val logoFile: File get() = File(appContext.filesDir, LOGO_FILE)

    /**
     * v1.13: al primo avvio, se l'utente non ha ancora un logo, installa il
     * logo header di default distribuito nell'APK (assets/header_default.png).
     * Il comportamento successivo (modifica/eliminazione) resta invariato:
     * setLogo sovrascrive, deleteLogo rimuove definitivamente (il default NON
     * viene re-installato dopo una rimozione manuale, grazie al flag).
     */
    private fun seedDefaultLogoIfNeeded() {
        // FIX v1.16: rimosso il controllo su LOGO_SEEDED_FLAG. In precedenza,
        // se l'asset di default non poteva essere installato al primo avvio
        // (es. condivisione Android che arriva PRIMA del seed, o flag scritto
        // senza file), il logo restava null per sempre e la stampa condivisa
        // senza header falliva silenziosamente. Ora il default viene (ri)creato
        // ogni volta che manca il file, finché l'utente non lo elimina
        // esplicitamente (deleteLogo scrive KEY_LOGO_USER_REMOVED).
        if (logoFile.exists()) return
        if (prefs.getBoolean(KEY_LOGO_USER_REMOVED, false)) return
        try {
            appContext.assets.open(DEFAULT_LOGO_ASSET).use { input ->
                val raw = BitmapFactory.decodeStream(input) ?: return
                val scaled = ImageScale.fitWidth(raw, PRINT_WIDTH_DOTS)
                val gray = ImageScale.toGrayscale(scaled)
                logoFile.outputStream().use { out ->
                    gray.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                if (scaled != gray) scaled.recycle()
                if (raw != scaled) raw.recycle()
                prefs.edit().putBoolean(KEY_LOGO_IS_DEFAULT, true)
                    .putBoolean(LOGO_SEEDED_FLAG, true).apply()
            }
        } catch (_: Throwable) {
            // asset assente o corrotto: nessuna azione, l'app funziona senza logo
        }
    }

    fun hasLogo(): Boolean {
        seedDefaultLogoIfNeeded()
        return logoFile.exists()
    }

    /** Restituisce il logo già scalato a max 576 px di larghezza (null se assente) */
    fun getLogo(): Bitmap? {
        seedDefaultLogoIfNeeded()
        if (!logoFile.exists()) return null
        return try {
            val raw = BitmapFactory.decodeFile(logoFile.absolutePath) ?: return null
            ImageScale.fitWidth(raw, PRINT_WIDTH_DOTS)
        } catch (_: Throwable) {
            null
        }
    }

    /** Salva un nuovo logo (dalla galleria), convertendolo in scala di grigi e
     *  adattandolo alla larghezza di 576 punti. */
    fun setLogo(source: Bitmap) {
        val scaled = ImageScale.fitWidth(source, PRINT_WIDTH_DOTS)
        val gray = ImageScale.toGrayscale(scaled)
        logoFile.outputStream().use { out ->
            gray.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        if (scaled != gray) scaled.recycle()
        // logo personalizzato dall'utente: non e' piu' quello di default
        prefs.edit().putBoolean(KEY_LOGO_IS_DEFAULT, false)
            .putBoolean(LOGO_SEEDED_FLAG, true).apply()
    }

    fun isDefaultLogo(): Boolean =
        prefs.getBoolean(KEY_LOGO_IS_DEFAULT, false) && logoFile.exists()

    /** v1.13: reinstalla il logo di default dall'asset dell'APK. */
    fun restoreDefaultLogo() {
        prefs.edit().remove(KEY_LOGO_USER_REMOVED).remove(LOGO_SEEDED_FLAG)
            .remove(KEY_LOGO_IS_DEFAULT).apply()
        seedDefaultLogoIfNeeded()
    }

    fun deleteLogo() {
        if (logoFile.exists()) logoFile.delete()
        // FIX v1.16: la rimozione esplicita è l'UNICO modo per impedire il
        // re-seed del default (prima bastava LOGO_SEEDED_FLAG scritto senza
        // file — es. seed fallito al primo avvio — e il logo restava null
        // per sempre, rompendo la stampa condivisa senza header).
        prefs.edit().putBoolean(KEY_LOGO_IS_DEFAULT, false)
            .putBoolean(LOGO_SEEDED_FLAG, true)
            .putBoolean(KEY_LOGO_USER_REMOVED, true).apply()
    }
}
