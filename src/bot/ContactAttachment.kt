package bot

import com.google.gson.JsonObject
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Verify the signed contact before trusting its phone or associating it with a user. */
object ContactAttachment {
    fun phone(body:JsonObject,userId:Long,token:String?):String {
        fun invalid():Nothing=throw RestartConversation("Нажмите «Поделиться номером телефона», чтобы отправить свой контакт из MAX.")
        if(token.isNullOrBlank()) invalid()
        try {
            val contacts=body.getAsJsonArray("attachments").map { it.asJsonObject }.filter { it.get("type")?.asString=="contact" }
            if(contacts.size!=1) invalid()
            val payload=contacts.single().requiredObject("payload")
            if(payload.requiredObject("max_info").requiredLong("user_id")!=userId) invalid()
            val vcard=payload.requiredString("vcf_info").replace("\\r\\n","\r\n")
            if(vcard.length>16384) invalid()
            val hash=payload.requiredString("hash")
            val supplied=if(hash.matches(Regex("[0-9a-fA-F]{64}"))) HexFormat.of().parseHex(hash) else Base64.getDecoder().decode(hash)
            val mac=Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8),"HmacSHA256"))
            if(!MessageDigest.isEqual(mac.doFinal(vcard.toByteArray(Charsets.UTF_8)),supplied)) invalid()
            val lines=vcard.replace(Regex("\r?\n[ \t]"),"").lineSequence().toList()
            if(lines.firstOrNull()!="BEGIN:VCARD" || lines.none { it=="END:VCARD" }) invalid()
            val phones=lines.mapNotNull { Regex("(?i)^(?:item[0-9]+\\.)?TEL(?:;[^:]*)?:(.*)$").matchEntire(it)?.groupValues?.get(1) }
                .map { normalizePhone(it.replaceFirst(Regex("(?i)^tel:"),"")) }.distinct()
            return phones.singleOrNull() ?: invalid()
        } catch(e:RestartConversation) { throw e }
        catch(_:RuntimeException) { invalid() }
    }
    private fun normalizePhone(value:String):String {
        require(value.matches(Regex("[+0-9() .-]+")))
        var digits=value.filter { it.isDigit() }
        if(digits.length==10) digits="7$digits"
        if(digits.length==11 && digits.startsWith("8")) digits="7"+digits.drop(1)
        require(digits.length in 10..15 && !digits.startsWith("0"))
        return "+$digits"
    }
}
