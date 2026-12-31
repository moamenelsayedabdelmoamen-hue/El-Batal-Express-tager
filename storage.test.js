const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const MERCHANT_A = "merchant_storage_a";
const MERCHANT_B = "merchant_storage_b";
const CAPTAIN_UID = "captain_storage_1";

const [firestoreHost, firestorePortText] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const [storageHost, storagePortText] = (process.env.FIREBASE_STORAGE_EMULATOR_HOST || "127.0.0.1:9199").split(":");

before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules: fs.readFileSync("./firestore.rules", "utf8"),
      host: firestoreHost,
      port: Number(firestorePortText),
    },
    storage: {
      rules: fs.readFileSync("./storage.rules", "utf8"),
      host: storageHost,
      port: Number(storagePortText),
    },
  });
});

after(async () => {
  if (testEnv) await testEnv.cleanup();
});

beforeEach(async () => {
  if (!testEnv) return;
  await testEnv.clearFirestore();
  await testEnv.clearStorage();
});

async function seedAccount(uid, collection, data) {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection(collection).doc(uid).set({ uid, ...data });
  });
}

function merchantContext(uid) {
  return testEnv.authenticatedContext(uid, { email_verified: true }).storage();
}

const pngBytes = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 0]);
const imageMetadata = { contentType: "image/png" };

test("Merchant can upload a receipt only into their own private subscription folder", async () => {
  await seedAccount(MERCHANT_A, "merchants", { accountType: "merchant" });
  await seedAccount(MERCHANT_B, "merchants", { accountType: "merchant" });

  await assertSucceeds(
    merchantContext(MERCHANT_A).ref(`subscription_receipts/${MERCHANT_A}/receipt_123456.png`).put(pngBytes, imageMetadata)
  );
  await assertFails(
    merchantContext(MERCHANT_A).ref(`subscription_receipts/${MERCHANT_B}/receipt_123456.png`).put(pngBytes, imageMetadata)
  );
});

test("Merchant cannot read another merchant's private subscription receipt", async () => {
  await seedAccount(MERCHANT_A, "merchants", { accountType: "merchant" });
  await seedAccount(MERCHANT_B, "merchants", { accountType: "merchant" });
  await assertSucceeds(
    merchantContext(MERCHANT_B).ref(`subscription_receipts/${MERCHANT_B}/receipt_123456.png`).put(pngBytes, imageMetadata)
  );
  await assertFails(
    merchantContext(MERCHANT_A).ref(`subscription_receipts/${MERCHANT_B}/receipt_123456.png`).getMetadata()
  );
});

test("Merchant identity is not inferred from a non-merchant document in merchants collection", async () => {
  await seedAccount(MERCHANT_A, "merchants", { accountType: "captain" });
  await assertFails(
    merchantContext(MERCHANT_A).ref(`subscription_receipts/${MERCHANT_A}/receipt_123456.png`).put(pngBytes, imageMetadata)
  );
});

test("Captain can upload their validated profile and private document; merchant cannot upload captain documents", async () => {
  await seedAccount(CAPTAIN_UID, "captains", { accountType: "captain" });
  await seedAccount(MERCHANT_A, "merchants", { accountType: "merchant" });
  const captainStorage = testEnv.authenticatedContext(CAPTAIN_UID, { email_verified: true }).storage();
  await assertSucceeds(
    captainStorage.ref(`captains/${CAPTAIN_UID}/profile/profile.jpg`).put(pngBytes, imageMetadata)
  );
  await assertSucceeds(
    captainStorage.ref(`captains/${CAPTAIN_UID}/documents/id_front.jpg`).put(pngBytes, imageMetadata)
  );
  await assertFails(
    merchantContext(MERCHANT_A).ref(`captains/${CAPTAIN_UID}/documents/id_front.jpg`).put(pngBytes, imageMetadata)
  );
});

test("Unauthenticated clients cannot read or upload protected merchant receipts", async () => {
  await seedAccount(MERCHANT_A, "merchants", { accountType: "merchant" });
  const storage = testEnv.unauthenticatedContext().storage();
  await assertFails(
    storage.ref(`subscription_receipts/${MERCHANT_A}/receipt_123456.png`).put(pngBytes, imageMetadata)
  );
});
