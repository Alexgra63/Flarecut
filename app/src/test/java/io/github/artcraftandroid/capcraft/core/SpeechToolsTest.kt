package io.github.artcraftandroid.capcraft.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechToolsTest {

    @Test
    fun detectLanguage_identifiesNonLatinScripts() {
        assertEquals("ja", SpeechTools.detectLanguage("こんにちは世界").code)
        assertEquals("ko", SpeechTools.detectLanguage("안녕하세요 여러분").code)
        assertEquals("zh", SpeechTools.detectLanguage("你好世界").code)
        assertEquals("hi", SpeechTools.detectLanguage("नमस्ते दुनिया").code)
        assertEquals("ru", SpeechTools.detectLanguage("Привет мир").code)
        assertEquals("ar", SpeechTools.detectLanguage("مرحبا بالعالم").code)
        assertEquals("ur", SpeechTools.detectLanguage("آپ کیسے ہیں").code)
    }

    @Test
    fun detectLanguage_identifiesLatinLanguagesAndFallback() {
        assertEquals("en", SpeechTools.detectLanguage("Hello, welcome to the video editor.").code)
        assertEquals("es", SpeechTools.detectLanguage("Hola, ¿cómo estás? Gracias por venir mañana.").code)
        assertEquals("fr", SpeechTools.detectLanguage("Bonjour les amis, merci pour votre aide.").code)
        assertEquals("de", SpeechTools.detectLanguage("Hallo, danke für die schöne Musik und das Video.").code)
        assertEquals("pt", SpeechTools.detectLanguage("Olá, muito obrigado pela sua atenção, não esqueça.").code)
        assertEquals("it", SpeechTools.detectLanguage("Ciao amici, grazie per questo video.").code)
        assertEquals("fr", SpeechTools.detectLanguage("", defaultLocaleLang = "fr").code)
        assertEquals("en", SpeechTools.detectLanguage("", defaultLocaleLang = "zz").code)
    }
}
