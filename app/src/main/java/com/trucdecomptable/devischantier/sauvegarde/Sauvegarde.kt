package com.trucdecomptable.devischantier.sauvegarde

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.trucdecomptable.devischantier.data.BaseLocale
import com.trucdecomptable.devischantier.data.Reglages
import com.trucdecomptable.devischantier.util.Diag
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sauvegarde complète, chiffrée par une phrase secrète choisie par l'artisan
 * (S-03) : elle se restaure sur un nouveau téléphone, ce qu'un chiffrement lié
 * au Keystore du téléphone ne permettrait pas. Le fichier contient la base
 * (devis, clients, catalogue, achats) et les réglages, jamais la clé API.
 *
 * Sauvegarde automatique : un dossier choisi par l'artisan (un dossier Google
 * Drive via l'application Fichiers fonctionne) reçoit la dernière archive.
 */
object Sauvegarde {

    private const val MAGIE = "DCB1"
    private const val ITERATIONS = 120_000
    private const val LONGUEUR_CLE = 256
    /** Borne de l'archive décompressée : un zip bomb ne doit pas vider la mémoire. */
    private const val TAILLE_MAX = 200L * 1024 * 1024
    private const val ENTETE_SQLITE = "SQLite format 3\u0000"

    data class Resultat(val ok: Boolean, val message: String, val fichier: File? = null)

    fun nomFichier(): String {
        val horodatage = SimpleDateFormat("yyyyMMdd-HHmm", Locale.FRANCE).format(Date())
        return "devis-chantier-$horodatage.dcb"
    }

    /** Archive chiffrée dans filesDir/sauvegardes, prête à partager. */
    fun exporter(context: Context, reglages: Reglages, motDePasse: String): Resultat = runCatching {
        require(motDePasse.length >= 6) { "La phrase secrète doit faire au moins 6 caractères." }
        val archive = construireArchive(context, reglages)
        val dossier = File(context.filesDir, "sauvegardes").apply { mkdirs() }
        val fichier = File(dossier, nomFichier())
        fichier.writeBytes(chiffrer(archive, motDePasse))
        reglages.sauvegardeDerniere = System.currentTimeMillis()
        Diag.record("sauvegarde", "archive chiffrée ${fichier.name} (${fichier.length() / 1024} Ko)")
        Resultat(true, "Sauvegarde chiffrée créée : ${fichier.name}", fichier)
    }.getOrElse {
        Diag.record("sauvegarde/export", it)
        Resultat(false, "Échec de la sauvegarde : ${it.message}")
    }

    /** Écrit la sauvegarde dans le dossier choisi (SAF : Drive, SD, Nextcloud…). */
    fun exporterVersDossier(
        context: Context,
        reglages: Reglages,
        uriDossier: Uri,
        motDePasse: String,
    ): Resultat = runCatching {
        require(motDePasse.length >= 6) { "Phrase secrète trop courte." }
        val archive = construireArchive(context, reglages)
        val contenu = chiffrer(archive, motDePasse)
        val nom = nomFichier()
        val resolver = context.contentResolver
        val document = DocumentsContract.createDocument(
            resolver,
            uriDossier,
            "application/octet-stream",
            nom,
        ) ?: error("Impossible de créer le fichier dans le dossier choisi.")
        resolver.openOutputStream(document)?.use { it.write(contenu) }
            ?: error("Dossier en écriture impossible.")
        reglages.sauvegardeDerniere = System.currentTimeMillis()
        Diag.record("sauvegarde", "copie automatique écrite : $nom")
        Resultat(true, "Sauvegarde automatique écrite : $nom")
    }.getOrElse {
        Diag.record("sauvegarde/auto", it)
        Resultat(false, "Sauvegarde automatique impossible : ${it.message}")
    }

    /** Restaure une archive : la base est remplacée, l'application doit être relancée. */
    fun restaurer(context: Context, octets: ByteArray, motDePasse: String): Resultat = runCatching {
        val archive = dechiffrer(octets, motDePasse) ?: error("Phrase secrète incorrecte ou fichier abîmé.")
        val entrees = lireArchive(archive)
        val base = entrees["devis-chantier.db"] ?: error("Archive sans base de données.")
        verifierBase(base)
        BaseLocale.fermer()
        val cible = context.getDatabasePath(BaseLocale.NOM_FICHIER)
        cible.parentFile?.mkdirs()
        // L'ancienne base est conservée avant écrasement : une restauration
        // ratée ne doit pas détruire les données en place (revue 4.3).
        if (cible.exists()) {
            runCatching { cible.copyTo(File(cible.path + ".bak"), overwrite = true) }
        }
        cible.writeBytes(base)
        // Un ancien journal WAL rejouerait l'état précédent : on l'efface.
        listOf("-wal", "-shm").forEach { suffixe ->
            File(cible.path + suffixe).takeIf { it.exists() }?.delete()
        }
        // Les réglages voyagent avec la base : sans eux, SIREN, assurance et
        // TVA sont perdus à la restauration (revue 3.6).
        entrees["reglages.json"]?.let { ecrireReglages(context, String(it, Charsets.UTF_8)) }
        Diag.record("sauvegarde", "base restaurée (${base.size / 1024} Ko)")
        Resultat(true, "Sauvegarde restaurée. Fermez puis relancez l'application.")
    }.getOrElse {
        Diag.record("sauvegarde/restauration", it)
        Resultat(false, "Restauration impossible : ${it.message}")
    }

    /** Refuse un fichier qui n'est pas une base SQLite : l'écraser détruirait tout. */
    private fun verifierBase(base: ByteArray) {
        require(base.size > 512) { "Le fichier de base est vide ou tronqué." }
        val entete = String(base.copyOfRange(0, ENTETE_SQLITE.length), Charsets.US_ASCII)
        require(entete == ENTETE_SQLITE) { "Ce fichier n'est pas une base de données Devis Chantier." }
    }

    // ------------------------------------------------------------- intérieur

    private fun construireArchive(context: Context, reglages: Reglages): ByteArray {
        val base = context.getDatabasePath(BaseLocale.NOM_FICHIER)
        val octetsBase = runCatching {
            // Checkpoint : sans lui, les dernières écritures restent dans le WAL.
            BaseLocale.obtenir(context).openHelper.writableDatabase
                .query("PRAGMA wal_checkpoint(TRUNCATE)")?.use { it.moveToFirst() }
            base.readBytes()
        }.getOrElse {
            Diag.record("sauvegarde/checkpoint", it)
            base.readBytes()
        }

        val informations = JSONObject()
            .put("application", "Devis Chantier")
            .put("date", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.FRANCE).format(Date()))
            .put("entreprise", reglages.entrepriseNom)
            .put("version_format", 1)
            .toString()

        val sortie = ByteArrayOutputStream()
        ZipOutputStream(sortie).use { zip ->
            zip.putNextEntry(ZipEntry(BaseLocale.NOM_FICHIER))
            zip.write(octetsBase)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("reglages.json"))
            zip.write(lireReglages(context).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("informations.json"))
            zip.write(informations.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return sortie.toByteArray()
    }

    /**
     * Les réglages partent avec la base, sauf ce qui ne peut pas voyager :
     * la clé API et la phrase secrète (chiffrées par le Keystore du téléphone),
     * les chemins de fichiers locaux et le dossier SAF de sauvegarde.
     */
    private fun lireReglages(context: Context): String {
        val prefs = context.getSharedPreferences("reglages", Context.MODE_PRIVATE)
        val racine = JSONObject()
        prefs.all.forEach { (cle, valeur) ->
            val exclue = cle.startsWith("ia_") || cle.endsWith("_chemin") ||
                cle == "sauvegarde_mdp_chiffre" || cle == "sauvegarde_mdp_non_securise" ||
                cle == "sauvegarde_dossier" || cle == "sauvegarde_derniere"
            if (!exclue && (valeur is Boolean || valeur is Int || valeur is Long ||
                    valeur is Float || valeur is String)
            ) {
                racine.put(cle, valeur)
            }
        }
        return racine.toString()
    }

    private fun ecrireReglages(context: Context, texte: String) {
        val racine = runCatching { JSONObject(texte) }.getOrNull() ?: return
        val prefs = context.getSharedPreferences("reglages", Context.MODE_PRIVATE)
        val editeur = prefs.edit()
        racine.keys().forEach { cle ->
            when (val valeur = racine.get(cle)) {
                is Boolean -> editeur.putBoolean(cle, valeur)
                is Int -> editeur.putInt(cle, valeur)
                is Long -> editeur.putLong(cle, valeur)
                is Double -> editeur.putFloat(cle, valeur.toFloat())
                is String -> editeur.putString(cle, valeur)
            }
        }
        editeur.apply()
    }

    private fun lireArchive(octets: ByteArray): Map<String, ByteArray> {
        val entrees = mutableMapOf<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(octets)).use { zip ->
            var entree: ZipEntry? = zip.nextEntry
            while (entree != null) {
                // Lecture bornée : une archive qui prétend se décompresser en
                // plusieurs gigaoctets est refusée avant de vider la mémoire.
                val contenu = lireAuPlus(zip, TAILLE_MAX - total)
                total += contenu.size
                entrees[entree.name.substringAfterLast('/')] = contenu
                zip.closeEntry()
                entree = zip.nextEntry
            }
        }
        return entrees
    }

    private fun lireAuPlus(flux: ZipInputStream, maximum: Long): ByteArray {
        val sortie = ByteArrayOutputStream()
        val tampon = ByteArray(32 * 1024)
        var lu = flux.read(tampon)
        var total = 0L
        while (lu != -1) {
            total += lu
            require(total <= maximum) { "Archive trop volumineuse pour être restaurée." }
            sortie.write(tampon, 0, lu)
            lu = flux.read(tampon)
        }
        return sortie.toByteArray()
    }

    /** PBKDF2-HMAC-SHA256 puis AES-GCM. Entête : magie + sel + IV. */
    fun chiffrer(clair: ByteArray, motDePasse: String): ByteArray {
        val sel = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cle = deriver(motDePasse, sel)
        val chiffreur = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, cle, GCMParameterSpec(128, iv))
        }
        val corps = chiffreur.doFinal(clair)
        return MAGIE.toByteArray(Charsets.US_ASCII) + sel + iv + corps
    }

    fun dechiffrer(paquet: ByteArray, motDePasse: String): ByteArray? = runCatching {
        if (paquet.size < 4 + 16 + 12 + 16) return null
        val magie = String(paquet.copyOfRange(0, 4), Charsets.US_ASCII)
        if (magie != MAGIE) return null
        val sel = paquet.copyOfRange(4, 20)
        val iv = paquet.copyOfRange(20, 32)
        val corps = paquet.copyOfRange(32, paquet.size)
        val cle = deriver(motDePasse, sel)
        val dechiffreur = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, cle, GCMParameterSpec(128, iv))
        }
        dechiffreur.doFinal(corps)
    }.onFailure { Diag.record("sauvegarde/dechiffrement", it) }.getOrNull()

    private fun deriver(motDePasse: String, sel: ByteArray): SecretKeySpec {
        val specification = PBEKeySpec(motDePasse.toCharArray(), sel, ITERATIONS, LONGUEUR_CLE)
        val usine = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(usine.generateSecret(specification).encoded, "AES")
    }

    /** Purge des archives locales au-delà de la durée de conservation (R-03). */
    fun purger(context: Context, moisConservation: Int) {
        val dossier = File(context.filesDir, "sauvegardes")
        if (!dossier.exists() || moisConservation <= 0) return
        val limite = System.currentTimeMillis() - moisConservation * 30L * 86_400_000L
        dossier.listFiles()?.forEach { if (it.lastModified() < limite) it.delete() }
    }
}
