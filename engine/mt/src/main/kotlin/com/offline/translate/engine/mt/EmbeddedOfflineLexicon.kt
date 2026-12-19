package com.offline.translate.engine.mt

/**
 * Expanded embedded offline trilingual lexicon (RU <-> EN <-> TR) bundled inside the APK.
 * Provides instant offline translation for conversational, travel, emergency, and industrial engineering
 * phrases even before ML Kit On-Device neural models (~60 MB) are downloaded.
 */
object EmbeddedOfflineLexicon {

    data class TrilingualEntry(
        val ru: String,
        val en: String,
        val tr: String
    )

    private val entries = listOf(
        // Greetings & polite expressions
        TrilingualEntry("доброе утро", "good morning", "günaydın"),
        TrilingualEntry("добрый день", "good afternoon", "iyi günler"),
        TrilingualEntry("добрый вечер", "good evening", "iyi akşamlar"),
        TrilingualEntry("спокойной ночи", "good night", "iyi geceler"),
        TrilingualEntry("привет", "hello", "merhaba"),
        TrilingualEntry("здравствуйте", "hello", "merhaba"),
        TrilingualEntry("до свидания", "goodbye", "hoşça kalın"),
        TrilingualEntry("пока", "bye", "görüşürüz"),
        TrilingualEntry("как дела", "how are you", "nasılsın"),
        TrilingualEntry("у меня всё хорошо", "I am fine", "iyiyim"),
        TrilingualEntry("большое спасибо", "thank you very much", "çok teşekkür ederim"),
        TrilingualEntry("спасибо", "thank you", "teşekkür ederim"),
        TrilingualEntry("пожалуйста", "please", "lütfen"),
        TrilingualEntry("не за что", "you are welcome", "rica ederim"),
        TrilingualEntry("извините", "excuse me", "affedersiniz"),
        TrilingualEntry("простите", "sorry", "özür dilerim"),
        TrilingualEntry("да", "yes", "evet"),
        TrilingualEntry("нет", "no", "hayır"),
        TrilingualEntry("хорошо", "good", "iyi"),
        TrilingualEntry("плохо", "bad", "kötü"),
        TrilingualEntry("отлично", "excellent", "harika"),
        TrilingualEntry("понятно", "understood", "anlaşıldı"),
        TrilingualEntry("я не понимаю", "I do not understand", "anlamıyorum"),
        TrilingualEntry("я понимаю", "I understand", "anlıyorum"),
        TrilingualEntry("повторите пожалуйста", "please repeat", "lütfen tekrar edin"),
        TrilingualEntry("говорите медленнее", "speak slower", "daha yavaş konuşun"),
        TrilingualEntry("вы говорите по-русски", "do you speak Russian", "Rusça biliyor musunuz"),
        TrilingualEntry("вы говорите по-английски", "do you speak English", "İngilizce biliyor musunuz"),
        TrilingualEntry("вы говорите по-турецки", "do you speak Turkish", "Türkçe biliyor musunuz"),

        // Travel, directions & everyday life
        TrilingualEntry("где находится", "where is", "nerede"),
        TrilingualEntry("сколько это стоит", "how much does it cost", "bu ne kadar"),
        TrilingualEntry("аэропорт", "airport", "havalimanı"),
        TrilingualEntry("гостиница", "hotel", "otel"),
        TrilingualEntry("ресторан", "restaurant", "restoran"),
        TrilingualEntry("больница", "hospital", "hastane"),
        TrilingualEntry("аптека", "pharmacy", "eczane"),
        TrilingualEntry("вода", "water", "su"),
        TrilingualEntry("еда", "food", "yemek"),
        TrilingualEntry("счёт пожалуйста", "the bill please", "hesap lütfen"),
        TrilingualEntry("направо", "to the right", "sağa"),
        TrilingualEntry("налево", "to the left", "sola"),
        TrilingualEntry("прямо", "straight ahead", "düz"),
        TrilingualEntry("сегодня", "today", "bugün"),
        TrilingualEntry("завтра", "tomorrow", "yarın"),
        TrilingualEntry("вчера", "yesterday", "dün"),
        TrilingualEntry("сейчас", "now", "şimdi"),
        TrilingualEntry("позже", "later", "sonra"),

        // Emergency & Safety
        TrilingualEntry("помогите", "help", "yardım edin"),
        TrilingualEntry("нужна помощь", "need help", "yardım lazım"),
        TrilingualEntry("вызовите врача", "call a doctor", "doktor çağırın"),
        TrilingualEntry("пожар", "fire", "yangın"),
        TrilingualEntry("внимание", "attention", "dikkat"),
        TrilingualEntry("опасно", "danger", "tehlike"),
        TrilingualEntry("высокое напряжение", "high voltage", "yüksek gerilim"),
        TrilingualEntry("аварийная остановка", "emergency stop", "acil durdurma"),
        TrilingualEntry("безопасность", "safety", "güvenlik"),
        TrilingualEntry("каска", "helmet", "baret"),
        TrilingualEntry("перчатки", "gloves", "eldiven"),

        // Actions & Commands
        TrilingualEntry("остановите", "stop", "durdurun"),
        TrilingualEntry("запустите", "start", "başlatın"),
        TrilingualEntry("проверьте", "verify", "kontrol edin"),
        TrilingualEntry("откройте", "open", "açın"),
        TrilingualEntry("закройте", "close", "kapatın"),
        TrilingualEntry("включите", "turn on", "açın"),
        TrilingualEntry("выключите", "turn off", "kapatın"),
        TrilingualEntry("замените", "replace", "değiştirin"),
        TrilingualEntry("подключите", "connect", "bağlayın"),
        TrilingualEntry("отключите", "disconnect", "bağlantıyı kesin"),
        TrilingualEntry("подождите", "wait", "bekleyin"),
        TrilingualEntry("готово", "ready", "hazır"),

        // Technical & Engineering vocabulary
        TrilingualEntry("рабочее давление", "operating pressure", "çalışma basıncı"),
        TrilingualEntry("давление", "pressure", "basınç"),
        TrilingualEntry("температура", "temperature", "sıcaklık"),
        TrilingualEntry("при температуре", "at temperature", "sıcaklıkta"),
        TrilingualEntry("при частоте", "at frequency", "frekansında"),
        TrilingualEntry("частота", "frequency", "frekans"),
        TrilingualEntry("напряжение питания", "supply voltage", "besleme gerilimi"),
        TrilingualEntry("напряжение", "voltage", "gerilim"),
        TrilingualEntry("ток", "current", "akım"),
        TrilingualEntry("мощность", "power", "güç"),
        TrilingualEntry("сопротивление", "resistance", "direnç"),
        TrilingualEntry("заземление", "grounding", "topraklama"),
        TrilingualEntry("кабель", "cable", "kablo"),
        TrilingualEntry("щит управления", "control panel", "kontrol panosu"),
        TrilingualEntry("двигатель", "motor", "motor"),
        TrilingualEntry("насос", "pump", "pompa"),
        TrilingualEntry("компрессор", "compressor", "kompresör"),
        TrilingualEntry("генератор", "generator", "jeneratör"),
        TrilingualEntry("трансформатор", "transformer", "transformatör"),
        TrilingualEntry("датчик", "sensor", "sensör"),
        TrilingualEntry("манометр", "pressure gauge", "manometre"),
        TrilingualEntry("трубопровод", "pipeline", "boru hattı"),
        TrilingualEntry("труба", "pipe", "boru"),
        TrilingualEntry("фланец", "flange", "flanş"),
        TrilingualEntry("болт", "bolt", "cıvata"),
        TrilingualEntry("гайка", "nut", "somun"),
        TrilingualEntry("сварка", "welding", "kaynak"),
        TrilingualEntry("чертеж", "drawing", "çizim"),
        TrilingualEntry("схема", "schematic", "şema"),
        TrilingualEntry("оборудование", "equipment", "ekipman"),
        TrilingualEntry("система", "system", "sistem"),
        TrilingualEntry("ошибка", "error", "hata"),
        TrilingualEntry("неисправность", "fault", "arıza"),
        TrilingualEntry("утечка", "leak", "sızıntı"),
        TrilingualEntry("ремонт", "repair", "onarım"),
        TrilingualEntry("техническое обслуживание", "maintenance", "bakım"),
        TrilingualEntry("испытание", "test", "test"),
        TrilingualEntry("инженер", "engineer", "mühendis"),
        TrilingualEntry("строительная площадка", "construction site", "şantiye"),
        TrilingualEntry("бетон", "concrete", "beton"),
        TrilingualEntry("арматура", "rebar", "inşaat demiri"),
        TrilingualEntry("скважина", "well", "kuyu"),
        TrilingualEntry("бурение", "drilling", "sondaj"),
        TrilingualEntry("нефть", "oil", "petrol"),
        TrilingualEntry("газ", "gas", "gaz"),
        TrilingualEntry("на", "on", "üzerinde"),
        TrilingualEntry("в", "in", "içinde"),
        TrilingualEntry("и", "and", "ve"),
        TrilingualEntry("или", "or", "veya"),
        TrilingualEntry("составляет", "is", "seviyesindedir"),
        TrilingualEntry("при", "at", "değerinde"),
        TrilingualEntry("функции", "of function", "fonksiyonunun"),
        TrilingualEntry("в модуле", "in module", "modülünde"),
        TrilingualEntry("контроллера", "of controller", "kontrolör"),
        TrilingualEntry("шины", "of bus", "bara"),
        TrilingualEntry("и ток", "and current", "ve akımı")
    )

    private val dictionaryByPair: Map<String, List<Pair<String, String>>> by lazy {
        val map = mutableMapOf<String, MutableList<Pair<String, String>>>()
        val langs = listOf("ru", "en", "tr")
        for (src in langs) {
            for (tgt in langs) {
                if (src == tgt) continue
                val key = "$src-$tgt"
                val list = mutableListOf<Pair<String, String>>()
                for (e in entries) {
                    val s = when (src) { "ru" -> e.ru; "tr" -> e.tr; else -> e.en }
                    val t = when (tgt) { "ru" -> e.ru; "tr" -> e.tr; else -> e.en }
                    list.add(s to t)
                }
                list.sortByDescending { it.first.length }
                map[key] = list
            }
        }
        map
    }

    fun translateOffline(text: String, sourceLang: String, targetLang: String): Pair<String, Float> {
        val list = dictionaryByPair["${sourceLang.lowercase()}-${targetLang.lowercase()}"]
            ?: return text to 0f

        var working = text
        var matchedChars = 0
        for ((srcPhrase, tgtPhrase) in list) {
            val regex = Regex(
                """(?<![а-яА-ЯёЁa-zA-ZğüşıöçĞÜŞİÖÇ0-9_])${Regex.escape(srcPhrase)}(?![а-яА-ЯёЁa-zA-ZğüşıöçĞÜŞİÖÇ0-9_])""",
                RegexOption.IGNORE_CASE
            )
            val matches = regex.findAll(working).count()
            if (matches > 0) {
                matchedChars += matches * srcPhrase.length
                working = regex.replace(working, tgtPhrase)
            }
        }

        val placeholderMatches = Regex("""__(?:NT|TERM)_\d+__""").findAll(working)
        for (m in placeholderMatches) {
            matchedChars += m.value.length
        }

        val totalMeaningfulChars = text.replace(Regex("""[\s.,!?;:\-()\[\]]+"""), "").length.coerceAtLeast(1)
        val coverage = (matchedChars.toFloat() / totalMeaningfulChars.toFloat()).coerceIn(0f, 1f)
        return working to coverage
    }
}
