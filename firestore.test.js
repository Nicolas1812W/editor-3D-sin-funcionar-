const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_001";
const BOB_UID = "bob_uid_002";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validProjectPayload(uid, createdDate) {
  return {
    userId: uid,
    name: "Edificio Norte - Planta 2",
    photoCount: 12,
    zoneCount: 2,
    vertexCount: 480,
    triangleCount: 320,
    originalTriangleCount: 640,
    decimationPercent: 50,
    renderMode: "TEXTURED",
    showGrid: true,
    cameraStateJson: "{}",
    createdAt: createdDate,
    updatedAt: createdDate,
  };
}

function validZonePayload(uid, projectId, createdDate) {
  return {
    userId: uid,
    projectId,
    name: "Pasillo Principal",
    zoneType: "PASILLO",
    floorLevel: 0,
    colorHex: "#06B6D4",
    originX: 0.0,
    originY: 0.0,
    originZ: 0.0,
    width: 2.2,
    height: 2.8,
    length: 6.5,
    headingDeg: 0.0,
    connectionType: "DETACHED",
    visible: true,
    isolated: false,
    floorMaterial: "Cerámica gris",
    wallMaterial: "Yeso blanco",
    ceilingMaterial: "Pladur liso",
    orderIndex: 0,
    createdAt: createdDate,
    updatedAt: createdDate,
  };
}

function validNotePayload(uid, projectId, createdDate, overrides = {}) {
  return {
    userId: uid,
    projectId,
    zoneId: "zone_01",
    title: "Entrada principal",
    description: "Puerta blindada de acceso al vestíbulo",
    category: "ACCESO",
    colorHex: "#06B6D4",
    posX: 1.5,
    posY: 2.2,
    posZ: -0.8,
    createdAt: createdDate,
    updatedAt: createdDate,
    ...overrides,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user cannot read or write projects or zones", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 2000);
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("projects").get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_1")
      .set(validProjectPayload(ALICE_UID, now))
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_1")
      .collection("zones").doc("zone_1")
      .set(validZonePayload(ALICE_UID, "proj_1", now))
  );
});

test("Authenticated owner: Kotlin-aligned project create, list, partial update, and delete succeed", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 10000);
  const projectRef = aliceDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_01");

  await assertSucceeds(projectRef.set(validProjectPayload(ALICE_UID, created)));
  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).collection("projects").get());

  // Partial update mirroring Kotlin CloudSyncRepository.updateProject
  await assertSucceeds(
    projectRef.update({
      name: "Edificio Norte Renovado",
      decimationPercent: 35,
      renderMode: "WIREFRAME",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject immutable createdAt mutation
  await assertFails(
    projectRef.update({
      createdAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject shadow/ghost field or @DocumentId 'id' in create payload
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_ghost").set({
      ...validProjectPayload(ALICE_UID, created),
      id: "proj_ghost",
    })
  );

  // Reject out-of-range decimationPercent (<15)
  await assertFails(
    projectRef.update({
      decimationPercent: 5,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject tampered future timestamp
  await assertFails(
    projectRef.update({
      name: "Future",
      updatedAt: new Date(Date.now() + 60000),
    })
  );

  await assertSucceeds(projectRef.delete());
});

test("Authenticated owner: zones require existing parent project and enforce schema", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 10000);
  const projectRef = aliceDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_01");
  const zoneRef = projectRef.collection("zones").doc("zone_01");

  // Orphaned zone creation without parent project must fail
  await assertFails(zoneRef.set(validZonePayload(ALICE_UID, "proj_01", created)));

  // Create parent project first, then create/list/update zone
  await assertSucceeds(projectRef.set(validProjectPayload(ALICE_UID, created)));
  await assertSucceeds(zoneRef.set(validZonePayload(ALICE_UID, "proj_01", created)));
  await assertSucceeds(projectRef.collection("zones").get());

  await assertSucceeds(
    zoneRef.update({
      visible: false,
      isolated: true,
      zoneType: "COCINA",
      length: 8.5,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject invalid zoneType outside the 13 architectural types
  await assertFails(
    zoneRef.update({
      zoneType: "TIPO_DESCONOCIDO",
      updatedAt: new Date(Date.now() - 900),
    })
  );

  // Reject immutable projectId modification
  await assertFails(
    zoneRef.update({
      projectId: "other_proj",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Authenticated owner: floating 3D notes require parent project and enforce schema & immutability", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 10000);
  const projectRef = aliceDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_notes");
  const noteRef = projectRef.collection("notes").doc("note_01");

  // Orphaned note creation without parent project must fail
  await assertFails(noteRef.set(validNotePayload(ALICE_UID, "proj_notes", created)));

  // Create parent project first, then create/list/update/delete note
  await assertSucceeds(projectRef.set(validProjectPayload(ALICE_UID, created)));
  await assertSucceeds(noteRef.set(validNotePayload(ALICE_UID, "proj_notes", created)));
  await assertSucceeds(projectRef.collection("notes").get());

  // Free-floating note with empty zoneId succeeds
  const freeNoteRef = projectRef.collection("notes").doc("note_free");
  await assertSucceeds(
    freeNoteRef.set(validNotePayload(ALICE_UID, "proj_notes", created, { zoneId: "", category: "LUGAR" }))
  );

  // Partial update mirroring CloudSyncRepository.upsertNotes
  await assertSucceeds(
    noteRef.update({
      title: "Cocina abierta",
      description: "Isla central con mesada de cuarzo",
      category: "MEDIDA",
      posY: 2.6,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject invalid category
  await assertFails(
    noteRef.update({
      category: "INVALIDA",
      updatedAt: new Date(Date.now() - 900),
    })
  );

  // Reject blank title
  await assertFails(
    noteRef.update({
      title: "",
      updatedAt: new Date(Date.now() - 900),
    })
  );

  // Reject immutable createdAt / projectId mutation
  await assertFails(
    noteRef.update({
      projectId: "other_proj",
      updatedAt: new Date(Date.now() - 900),
    })
  );

  await assertSucceeds(noteRef.delete());
});

test("Cross-user isolation: Bob cannot read, modify, or delete Alice's projects or zones", async () => {
  const created = new Date(Date.now() - 10000);
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice")
      .set(validProjectPayload(ALICE_UID, created));
    await db.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice")
      .collection("zones").doc("zone_alice")
      .set(validZonePayload(ALICE_UID, "proj_alice", created));
    await db.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice")
      .collection("notes").doc("note_alice")
      .set(validNotePayload(ALICE_UID, "proj_alice", created, { zoneId: "zone_alice" }));
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("projects").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice").get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice")
      .update({ name: "Hijacked", updatedAt: new Date(Date.now() - 1000) })
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice").delete()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice")
      .collection("zones").doc("zone_alice").get()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice")
      .collection("notes").doc("note_alice").get()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("projects").doc("proj_alice")
      .collection("notes").doc("note_alice")
      .update({ title: "Tampered", updatedAt: new Date(Date.now() - 1000) })
  );
});
