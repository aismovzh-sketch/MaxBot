package orders

/** Use the current revision, just as a fresh payment-method button does. */
fun chooseOnline(checkout: CheckoutService, key: String = "online") = checkout.store.current(10, 20)!!.let {
    requireNotNull(checkout.callback(10, 20, "order:online:${it.id}:${it.nonce}", key))
}
