// Jeopardy Engine v2: apply or verify MongoDB collections and indexes (spec 001, FR-001..FR-008).
//
// Usage (from the repository root):
//   MODE=apply  mongosh "$MONGODB_URI" --quiet --file db/mongo/jeopardy-schema.js
//   MODE=verify mongosh "$MONGODB_URI" --quiet --file db/mongo/jeopardy-schema.js
// Optional: JEOPARDY_DB (default: "database" in schema.json), SCHEMA_FILE (default db/mongo/schema.json).
//
// Exit codes: 0 = done / no differences, 1 = conflict or differences found, 2 = usage or file error.
// apply never drops or modifies an existing index: a same-name index with different keys or options
// stops the run (FR-007). verify never writes (FR-008).

const fs = require('fs');

function fail(code, msg) {
  print(msg);
  quit(code);
}

const mode = (process.env.MODE || 'apply').toLowerCase();
if (mode !== 'apply' && mode !== 'verify') {
  fail(2, `MODE must be "apply" or "verify", got "${mode}"`);
}
const schemaFile = process.env.SCHEMA_FILE || 'db/mongo/schema.json';
let schema;
try {
  schema = JSON.parse(fs.readFileSync(schemaFile, 'utf8'));
} catch (e) {
  fail(2, `Cannot read schema file ${schemaFile}: ${e.message}`);
}
const dbName = process.env.JEOPARDY_DB || schema.database;
if (!/^[A-Za-z0-9_-]{1,63}$/.test(dbName)) {
  fail(2, `Invalid database name "${dbName}"`);
}
const target = db.getSiblingDB(dbName);

// Default MongoDB index name: field_direction pairs joined with "_".
function indexName(key) {
  return Object.entries(key).map(([f, d]) => `${f}_${d}`).join('_');
}

// Canonical form for comparison: only the options this schema controls.
function canonical(key, options) {
  const o = options || {};
  return JSON.stringify({
    key: Object.entries(key).map(([f, d]) => [f, Number(d)]),
    unique: o.unique === true,
    expireAfterSeconds: o.expireAfterSeconds === undefined ? null : Number(o.expireAfterSeconds),
    partialFilterExpression: o.partialFilterExpression === undefined ? null : o.partialFilterExpression,
  });
}

function existingIndexes(collName) {
  const names = target.getCollectionNames();
  if (!names.includes(collName)) {
    return null;
  }
  const byName = {};
  for (const ix of target.getCollection(collName).getIndexes()) {
    if (ix.name === '_id_') continue;
    const opts = {};
    if (ix.unique !== undefined) opts.unique = ix.unique;
    if (ix.expireAfterSeconds !== undefined) opts.expireAfterSeconds = ix.expireAfterSeconds;
    if (ix.partialFilterExpression !== undefined) opts.partialFilterExpression = ix.partialFilterExpression;
    byName[ix.name] = { key: ix.key, options: opts };
  }
  return byName;
}

function validatorOptions(coll) {
  return coll.validator
    ? { validator: coll.validator, validationLevel: 'moderate', validationAction: 'error' }
    : {};
}

let changes = 0;
const differences = [];

for (const coll of schema.collections) {
  const existing = existingIndexes(coll.name);
  const wanted = {};
  for (const ix of coll.indexes) {
    wanted[indexName(ix.key)] = ix;
  }

  if (existing === null) {
    if (mode === 'verify') {
      differences.push(`missing collection ${coll.name}`);
      for (const name of Object.keys(wanted)) differences.push(`missing index ${coll.name}.${name}`);
      continue;
    }
    target.createCollection(coll.name, validatorOptions(coll));
    changes++;
    print(`created collection ${coll.name}`);
  } else if (coll.validator) {
    // Validators are safe to (re)apply in place: collMod changes the rule for future writes only.
    const info = target.getCollectionInfos({ name: coll.name })[0];
    const have = info && info.options ? info.options.validator : undefined;
    if (JSON.stringify(have) !== JSON.stringify(coll.validator)) {
      if (mode === 'verify') {
        differences.push(`different validator on ${coll.name}`);
      } else {
        target.runCommand(Object.assign({ collMod: coll.name }, validatorOptions(coll)));
        changes++;
        print(`updated validator ${coll.name}`);
      }
    }
  }

  const have = existing || {};
  for (const [name, ix] of Object.entries(wanted)) {
    if (!(name in have)) {
      if (mode === 'verify') {
        differences.push(`missing index ${coll.name}.${name}`);
        continue;
      }
      target.getCollection(coll.name).createIndex(ix.key, Object.assign({ name }, ix.options || {}));
      changes++;
      print(`created index ${coll.name}.${name}`);
      continue;
    }
    if (canonical(have[name].key, have[name].options) !== canonical(ix.key, ix.options)) {
      const msg = `index ${coll.name}.${name} exists with different keys or options: `
        + `have ${canonical(have[name].key, have[name].options)}, want ${canonical(ix.key, ix.options)}`;
      if (mode === 'apply') {
        fail(1, `CONFLICT: ${msg}. Nothing else was changed after this point; resolve it by hand.`);
      }
      differences.push(`different ${msg}`);
    }
  }
  if (mode === 'verify') {
    for (const name of Object.keys(have)) {
      if (!(name in wanted)) differences.push(`unexpected index ${coll.name}.${name}`);
    }
  }
}

if (mode === 'apply') {
  print(JSON.stringify({ mode, database: dbName, changes }));
  quit(0);
}
for (const d of differences) print(d);
print(JSON.stringify({ mode, database: dbName, differences: differences.length }));
quit(differences.length === 0 ? 0 : 1);
