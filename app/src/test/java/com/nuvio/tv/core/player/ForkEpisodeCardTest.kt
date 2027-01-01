package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.ForkEpisodeCard.Episode
import com.nuvio.tv.core.player.ForkEpisodeCard.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

/** Real release names from AIOStreams answers of 01/01/2027 (Demon Slayer, Kaguya, JJK and more). */
class ForkEpisodeCardTest {

    private val demonSlayer = listOf(
        Episode(1, 5, listOf("Il mio acciaio")),
        Episode(3, 2, listOf("Intrusione nel quartiere dei piaceri a.k.a. Infiltrazione nel quartiere dei piaceri")),
        Episode(3, 5, listOf("Si fa tutto in modo vistoso a.k.a. Le cose si faranno sgargianti!")),
        Episode(4, 2, listOf("Yoriichi Modello Zero")),
        Episode(4, 5, listOf("La katana incandescente a.k.a. La spada scarlatta"))
    )

    private fun ds(season: Int, episode: Int, id: String) =
        ForkEpisodeCard.build(demonSlayer, season, episode, id)!!

    @Test
    fun `a release titled as another episode is that episode, whatever its numbers say`() {
        val card = ds(3, 5, "kitsu:44081:5")
        val a = card.judge("Demon.Slayer.S03E05.La.Spada.Scarlatta.ITA.JPN.1080p.AMZN.WEB-DL.DDP2.0.H265-UBi.mkv")
        val b = card.judge("Demon.Slayer.3x05.La.Katana.Incandescente.ITA.JPN.1080p.WEB-DL.x264-UBi.mkv")
        assertEquals(Kind.OTHER, a.kind)
        assertEquals(4, a.otherSeason)
        assertEquals(5, a.otherEpisode)
        assertEquals(Kind.OTHER, b.kind)
        assertEquals(Kind.OTHER, ds(3, 2, "kitsu:44081:2").judge("Demon.Slayer.S03E02.Yoriichi.Modello.Zero.ITA.JPN.1080p.AMZN.WEB-DL.DDP2.0.H265-UBi.mkv").kind)
    }

    @Test
    fun `the right numbers without a title confirm, an arc name with no season stays unclear`() {
        val card = ds(3, 5, "kitsu:44081:5")
        assertEquals(Kind.CONFIRMED, card.judge("Demon.Slayer.Kimetsu.no.Yaiba.2019.S03E05.MULTI.VFF.1080p.WEBRip.VORBIS.2.0.x265-HAPPYRAT.mkv.mkv").kind)
        assertEquals(Kind.UNCERTAIN, card.judge("[Erai-raws] Kimetsu no Yaiba - Yuukaku Hen - 05 [1080p][HEVC][35CC2BCA].mkv").kind)
    }

    @Test
    fun `a season written after the name that belongs to another season is another episode`() {
        val kaguya = listOf(Episode(2, 12, listOf("Kaguya vuole essere fermata")), Episode(3, 12, listOf("Miyuki Shirogane vuole dirlo")))
        val card = ForkEpisodeCard.build(kaguya, 2, 12, "kitsu:42632:12")!!
        val verdict = card.judge("[Erai-raws] Kaguya 3 - 12 [1080p][Multiple Subtitle][06A3CFE3].mkv")
        assertEquals(Kind.OTHER, verdict.kind)
        assertEquals(3, verdict.otherSeason)
        assertEquals(Kind.UNCERTAIN, card.judge("[Sadame no Fansub and L'ANTISTRESS] Kaguya-sama - Love is War - 12 [1080p][AAC][Sub ITA].mkv").kind)
    }

    @Test
    fun `numbers counted from the first episode are this episode`() {
        // TMDB keeps Jujutsu Kaisen in one season, IMDb in two: S1E30 is IMDb S2E6.
        val jjk = (1..47).map { n ->
            Episode(1, n, listOf("Titolo numero $n della serie"), imdbSeason = if (n > 24) 2 else 1, imdbEpisode = if (n > 24) n - 24 else n)
        }
        val card = ForkEpisodeCard.build(jjk, 1, 30, "kitsu:45857:6")!!
        assertEquals(Kind.CONFIRMED, card.judge("Jujutsu Kaisen S02E30 1080p WEBDL x265 iTA ENG JAP AAC MultiSubs - iDN_CreW.mkv").kind)
        assertEquals(Kind.CONFIRMED, card.judge("JUJUTSU KAISEN S02E06 MULTi 1080p DSNP WEB-DL AAC2.0 H.264-Tsundere-Raws.mkv").kind)
        val s2e23 = ForkEpisodeCard.build(jjk, 1, 47, "kitsu:45857:23")!!
        assertEquals(Kind.UNCERTAIN, s2e23.judge(" Jujutsu Kaisen - Episode 23 - The Origin of Blind Obedience -II- 1080p Hybrid ITA BDRip x265 PCM 2.0 Kira [SEV].mkv").kind)
    }

    @Test
    fun `titles that differ only by a number are two episodes`() {
        val mha = listOf(Episode(2, 25, listOf("Incontro")), Episode(6, 6, listOf("Encounter 2")))
        val card = ForkEpisodeCard.build(mha, 2, 25, "kitsu:12268:25")!!
        assertEquals(Kind.CONFIRMED, card.judge("My.Hero.Academia.S02E25.Encounter.1080p.NF.WEB-DL.MULTi.AAC2.0.H.264-VARYG.mkv").kind)
    }

    @Test
    fun `html entities and underscores do not hide the title`() {
        val bleach = listOf(Episode(2, 4, listOf("Il nemico")), Episode(2, 17, listOf("Cuore di lupo")))
        val card = ForkEpisodeCard.build(bleach, 2, 17, "kitsu:46903:4")!!
        assertEquals(Kind.CONFIRMED, card.judge("Bleach - Thousand-Year Blood War - 2x04 - Cuore di lupo &-#40;WEB 1080p ITA-JAP,SUB ITA&#41;[by Maleno85 T7ST].mkv").kind)
        val mob = listOf(Episode(3, 7, listOf("Trasmissione n°1 ~Vacanze invernali~")))
        assertEquals(Kind.CONFIRMED, ForkEpisodeCard.build(mob, 3, 7, null)!!.judge("Mob Psycho 100_S03E07_Transmission 1 ~Winter Break~.mp4").kind)
    }

    @Test
    fun `a season pack of the right season confirms, a bare number on a later season does not`() {
        val vinland = (1..2).flatMap { s -> (1..24).map { e -> Episode(s, e, listOf("Vinland $s $e episodio")) } }
        val card = ForkEpisodeCard.build(vinland, 2, 13, "kitsu:44875:13")!!
        assertEquals(Kind.UNCERTAIN, card.judge(" Vinland Saga - 13 [Bluray.1080p.HEVC.AAC.ITA.FLAC.JAP.Sub.Ita] [59D91057].mkv").kind)
        assertEquals(Kind.CONFIRMED, card.judge("[Erai-raws] Vinland Saga Season 2 - 01 ~ 24 [1080p][BATCH][Multiple Subtitle]").kind)
        assertEquals(Kind.CONFIRMED, card.judge("Vinland.Saga.S02E06-13.DLMux.1080p.E-AC3-AC3.ITA.SUBS").kind)
    }

    @Test
    fun `a single season show takes a bare episode number`() {
        val chainsaw = (1..12).map { Episode(1, it, listOf("Chainsaw episodio numero $it")) }
        val card = ForkEpisodeCard.build(chainsaw, 1, 6, "kitsu:43806:6")!!
        assertEquals(Kind.CONFIRMED, card.judge(" Chainsaw Man - 06 [Bluray.1080p.HEVC.AAC.ITA.FLAC.JAP.Sub.Ita].mkv").kind)
        assertEquals(Kind.CONFIRMED, ForkEpisodeCard.build((1..37).map { Episode(1, it, listOf("Death Note ep $it")) }, 1, 18, null)!!
            .judge("Death.Note.E18.Compagni.iTALiAN.AC3.BDRip.x265-CORSAiR.mkv").kind)
    }

    @Test
    fun `inside each source confirmed come first, then unclear, another episode last`() {
        // JJK S2E5 from AIO Casa via kitsu:45857:29 (TMDB S1E29): the JJK 0 movie was first.
        val jjk = (1..59).map { Episode(1, it, listOf(if (it == 29) "Talento sprecato" else "JJK $it"), if (it > 24) 2 else 1, if (it > 24) it - 24 else it) }
        val card = ForkEpisodeCard.build(jjk, 1, 29, "kitsu:45857:29")!!
        val names = listOf(
            "AIO" to "Jujutsu Kaisen 0 [2021] 1080p Hybrid ITA BDRip x265 TrueHD 5.1 Kira [SEV].mkv",
            "AIO" to "Jujutsu Kaisen S02E29 1080p WEBDL x265 iTA ENG JAP AAC MultiSubs - iDN_CreW.mkv",
            "AIO" to "Jujutsu Kaisen S02E04 1080p WEBDL x265 iTA - iDN_CreW.mkv",
            "AIO" to "Jujutsu Kaisen - 29 - Talento sprecato.mkv",
            "AU" to "Jujutsu Kaisen 0 [2021].mkv",
            "AU" to "Jujutsu Kaisen - Ep 29 (Talento sprecato).mkv"
        )
        val ordered = ForkEpisodeCards.orderWithinRuns(
            names.map { it to card.judge(it.second).kind },
            sameRun = { a, b -> a.first.first == b.first.first },
            rank = { ForkEpisodeCards.rankOf(it.second) }
        ).map { it.first.second.take(22) to it.second }
        assertEquals(
            listOf(
                "Jujutsu Kaisen - 29 - " to Kind.CONFIRMED,
                "Jujutsu Kaisen 0 [2021" to Kind.UNCERTAIN,
                "Jujutsu Kaisen S02E29 " to Kind.UNCERTAIN,
                "Jujutsu Kaisen S02E04 " to Kind.OTHER,
                "Jujutsu Kaisen - Ep 29" to Kind.CONFIRMED,
                "Jujutsu Kaisen 0 [2021" to Kind.UNCERTAIN
            ),
            ordered
        )
    }
}
