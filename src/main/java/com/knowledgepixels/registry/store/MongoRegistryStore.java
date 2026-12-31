package com.knowledgepixels.registry.store;

import com.knowledgepixels.registry.RegistryDB;
import com.mongodb.client.ClientSession;

/**
 * The MongoDB backend: readers open a session on the client {@code RegistryDB} holds.
 */
public class MongoRegistryStore implements RegistryStore {

    @Override
    public RegistryReader reader() {
        ClientSession s = RegistryDB.getClient().startSession();
        return new MongoRegistryReader(s, true);
    }

    @Override
    public RegistryReader snapshotReader() {
        ClientSession s = RegistryDB.getClient().startSession();
        s.startTransaction();
        return new MongoRegistryReader(s, true);
    }

    /**
     * Not before {@code RegistryDB} has its client: a registry listens for requests as soon
     * as it starts, and gets its client a moment later.
     */
    @Override
    public boolean isReady() {
        return RegistryDB.getClient() != null;
    }

    @Override
    public void close() {
        if (RegistryDB.getClient() != null) {
            RegistryDB.getClient().close();
        }
    }

}
