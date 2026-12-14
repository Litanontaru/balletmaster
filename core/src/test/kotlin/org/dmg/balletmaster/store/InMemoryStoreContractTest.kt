package org.dmg.balletmaster.store

class InMemoryStoreContractTest : StoreContractTest() {
    override fun createStore(): Store = InMemoryStore()
}
