package orders

const val CONTACT_TEST_TOKEN="test-contact-token"
fun contactBody(phone:String="+79991234567",userId:Long=20,token:String=CONTACT_TEST_TOKEN):com.google.gson.JsonObject {
    val vcard="BEGIN:VCARD\r\nVERSION:3.0\r\nTEL;TYPE=cell:$phone\r\nFN:Test User\r\nEND:VCARD\r\n"
    val mac=javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(javax.crypto.spec.SecretKeySpec(token.toByteArray(),"HmacSHA256"))
    val hash=java.util.HexFormat.of().formatHex(mac.doFinal(vcard.toByteArray()))
    return com.google.gson.Gson().toJsonTree(mapOf("attachments" to listOf(mapOf("type" to "contact","payload" to mapOf("vcf_info" to vcard,"hash" to hash,"max_info" to mapOf("user_id" to userId)))))).asJsonObject
}
fun sharePhone(checkout:CheckoutService,phone:String="+79991234567",key:String="phone")=requireNotNull(checkout.contact(10,20,contactBody(phone),key))

/** Use the current revision, just as a fresh payment-method button does. */
fun chooseOnline(checkout: CheckoutService, key: String = "online") = checkout.store.current(10, 20)!!.let {
    requireNotNull(checkout.callback(10, 20, "order:online:${it.id}:${it.nonce}", key))
}
