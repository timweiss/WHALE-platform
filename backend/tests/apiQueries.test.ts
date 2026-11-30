import request from 'supertest';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { mkdtemp, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { usePool } from '../src/config/database';
import { makeExpressApp } from '../src';
import { Config } from '../src/config';
import jwt from 'jsonwebtoken';
import { initializeRepositories } from '../src/data/repositoryHelper';
import { Observability } from '../src/o11y';
import { DatabaseError } from '../src/config/errors';
import { tokenLifetimeDays } from '../src/controllers/enrolment';
import { Queue } from 'bullmq';
import { SensorReadingJobData } from '../src/queues/sensorReadingQueue';

// Mock observability to avoid actual logging during tests
const mockObservability: Observability = {
  logger: {
    debug: () => {},
    info: () => {},
    warn: () => {},
    error: () => {},
  },
  tracer: {
    startSpan: () => ({
      end: () => {},
      setStatus: () => {},
      setAttribute: () => {},
      setAttributes: () => {},
      addEvent: () => {},
      recordException: () => {},
      updateName: () => {},
      isRecording: () => false,
      spanContext: () => ({
        traceId: '',
        spanId: '',
        traceFlags: 0,
      }),
    }),
    startActiveSpan: (name: string, fn: unknown) => {
      if (typeof fn === 'function') {
        return fn({
          end: () => {},
          setStatus: () => {},
          setAttribute: () => {},
          setAttributes: () => {},
          addEvent: () => {},
          recordException: () => {},
          updateName: () => {},
          isRecording: () => false,
          spanContext: () => ({
            traceId: '',
            spanId: '',
            traceFlags: 0,
          }),
        });
      }
    },
  } as never,
};

const pool = usePool(mockObservability);
const app = makeExpressApp(
  pool,
  initializeRepositories(pool, mockObservability),
  mockObservability,
);

function generateAdminToken() {
  return jwt.sign({ role: 'admin' }, Config.auth.jwtSecret, {
    expiresIn: '30d',
  });
}

beforeEach(async () => {
  await pool.query('BEGIN');
});

afterEach(async () => {
  await pool.query('ROLLBACK');
});
afterAll(async () => {
  await pool.end();
});

// study tests

const dummyStudy = {
  enrolmentKey: 'key',
  name: 'name',
  maxEnrolments: -1,
  durationDays: 10,
  allocationStrategy: 'Sequential',
  description: 'description',
  contactEmail: 'email',
};

// required for every phase, null: nothing beyond the default is collected
const noSensorSettings = {
  uiTreeTextSettings: null,
  screenshotSettings: null,
};

async function initializeBetweenGroupsStudy() {
  const token = generateAdminToken();

  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const group1 = await request(app)
    .post(`/v1/study/${study.body.id}/group`)
    .set({ Authorization: 'Bearer ' + token })
    .send({
      internalName: 'group1',
      allocationOrder: 0,
      phases: [
        {
          internalName: 'baseline',
          fromDay: 0,
          durationDays: 3,
          interactionWidgetStrategy: 'Disabled',
          sensorSettings: noSensorSettings,
        },
        {
          internalName: 'treatment',
          fromDay: 3,
          durationDays: 4,
          interactionWidgetStrategy: 'Bucketed',
          sensorSettings: noSensorSettings,
        },
      ],
    });

  const group2 = await request(app)
    .post(`/v1/study/${study.body.id}/group`)
    .set({ Authorization: 'Bearer ' + token })
    .send({
      internalName: 'group2',
      allocationOrder: 1,
      phases: [
        {
          internalName: 'treatment',
          fromDay: 0,
          durationDays: 4,
          interactionWidgetStrategy: 'Bucketed',
          sensorSettings: noSensorSettings,
        },
        {
          internalName: 'baseline',
          fromDay: 4,
          durationDays: 3,
          interactionWidgetStrategy: 'Disabled',
          sensorSettings: noSensorSettings,
        },
      ],
    });
}

test('should not list studies', async () => {
  const res = await request(app).get('/v1/study');
  expect(res.statusCode).toBe(404);
});

test('should create a study', async () => {
  const token = generateAdminToken();
  const res = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);
  expect(res.statusCode).toBe(200);
  expect(res.body).toMatchObject(dummyStudy);
});

test('should fetch a study by id', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const res = await request(app).get(`/v1/study/${study.body.id}`);
  expect(res.statusCode).toBe(200);
  // the enrolment key is not revealed through the (enumerable) id
  expect(res.body).toMatchObject({
    enrolmentKey: '',
    name: 'name',
    id: study.body.id,
  });
});

test('should fail creating a study without required fields', async () => {
  const token = generateAdminToken();
  const res = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send({});
  expect(res.statusCode).toBe(400);
  expect(res.body).toEqual({
    error: 'Missing required fields (enrolmentKey or name)',
  });
});

test('should fail creating a study with duplicate enrolment key', async () => {
  const token = generateAdminToken();
  await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const res = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  expect(res.statusCode).toBe(400);
  expect(res.body).toEqual({
    error: 'Study with enrolment key already exists',
  });
});

// enrolment tests

test('study experimental group should have phases', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const group = await request(app)
    .post(`/v1/study/${study.body.id}/group`)
    .set({ Authorization: 'Bearer ' + token })
    .send({
      internalName: 'group1',
      allocationOrder: 0,
      phases: [
        {
          internalName: 'baseline',
          fromDay: 0,
          durationDays: 3,
          interactionWidgetStrategy: 'Disabled',
          sensorSettings: noSensorSettings,
        },
        {
          internalName: 'treatment',
          fromDay: 3,
          durationDays: 4,
          interactionWidgetStrategy: 'Bucketed',
          sensorSettings: noSensorSettings,
        },
      ],
    });

  expect(group.statusCode).toBe(200);
  expect(group.body.phases).toBeInstanceOf(Array);
  expect(group.body.phases).toHaveLength(2);
});

test('should enrol in study', async () => {
  await initializeBetweenGroupsStudy();

  const res = await request(app)
    .post('/v1/enrolment')
    .send({ enrolmentKey: 'key', source: null });

  expect(res.statusCode).toBe(200);
  expect(res.body).toHaveProperty('participantId');
  expect(res.body).toHaveProperty('token');
  expect(res.body).toHaveProperty('phases');
});

// enrolment failures

test.each(Array(30).fill(null))(
  'should enrol sequentially in study',
  async () => {
    await initializeBetweenGroupsStudy();

    // should start with baseline phase
    const participant1 = await request(app)
      .post('/v1/enrolment')
      .send({ enrolmentKey: 'key', source: null });

    // should start with treatment phase
    const participant2 = await request(app)
      .post('/v1/enrolment')
      .send({ enrolmentKey: 'key', source: null });

    expect(participant1.statusCode).toBe(200);
    expect(participant2.statusCode).toBe(200);
    expect(participant1.body.phases[0].interactionWidgetStrategy).toBe(
      'Disabled',
    );
    expect(participant2.body.phases[0].interactionWidgetStrategy).toBe(
      'Bucketed',
    );
  },
);

test('should fail because of missing experimental groups', async () => {
  const token = generateAdminToken();

  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const res = await request(app)
    .post('/v1/enrolment')
    .send({ enrolmentKey: 'key', source: null });

  expect(res.statusCode).toBe(400);
  expect(res.body.code).toBe('invalid_study_configuration');
  expect(
    res.body.error.startsWith(
      'Invalid Study Configuration: Study has no experimental groups',
    ),
  ).toBe(true);
});

// sensor reading tests

function makeReading(overrides: Record<string, unknown> = {}) {
  return {
    sensorType: 'type',
    data: 'data',
    timestamp: Date.now(),
    localId: randomUUID(),
    ...overrides,
  };
}

async function enrolParticipant(enrolmentKey = 'key') {
  const enrol = await request(app)
    .post('/v1/enrolment')
    .send({ enrolmentKey, source: null });
  expect(enrol.statusCode).toBe(200);
  return enrol.body as {
    token: string;
    studyId: number;
    phases: { interactionWidgetStrategy: string }[];
  };
}

test.each(['/v1/reading', '/v1/reading/1/file'])(
  'should not expose removed endpoint %s',
  async (path) => {
    await initializeBetweenGroupsStudy();
    const { token } = await enrolParticipant();

    const res = await request(app)
      .post(path)
      .set({ Authorization: 'Bearer ' + token })
      .send(makeReading());

    expect(res.statusCode).toBe(404);
  },
);

test('should create a batch of sensor readings', async () => {
  await initializeBetweenGroupsStudy();
  const { token } = await enrolParticipant();

  // no queue is injected in tests, so readings are written synchronously
  const res = await request(app)
    .post('/v1/reading/batch')
    .set({ Authorization: 'Bearer ' + token })
    .send([makeReading(), makeReading()]);

  expect(res.statusCode).toBe(200);
  const rows = await pool.query(
    'SELECT sensor_type, data FROM sensor_readings',
  );
  expect(rows.rows).toHaveLength(2);
  expect(rows.rows[0]).toMatchObject({ sensor_type: 'type', data: 'data' });
});

describe('sensor reading with a file', () => {
  const originalLocation = Config.app.uploadLocation;
  const jpeg = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 1, 2, 3]);

  beforeEach(async () => {
    Config.app.uploadLocation = await mkdtemp(path.join(tmpdir(), 'uploads-'));
  });

  afterEach(async () => {
    await rm(Config.app.uploadLocation, { recursive: true });
    Config.app.uploadLocation = originalLocation;
  });

  function upload(token: string, reading: unknown, file: Buffer = jpeg) {
    return request(app)
      .post('/v1/reading/file')
      .set({ Authorization: 'Bearer ' + token })
      .field(
        'reading',
        typeof reading === 'string' ? reading : JSON.stringify(reading),
      )
      .attach('file', file, { filename: '../../evil.jpg' });
  }

  async function storedFiles() {
    const entries = await readdir(Config.app.uploadLocation, {
      recursive: true,
      withFileTypes: true,
    });
    return entries.filter((e) => e.isFile()).map((e) => e.name);
  }

  async function storedRows() {
    const res = await pool.query(
      'SELECT r.enrolment_id, r.local_id, r.sensor_type, f.filename, f.path FROM sensor_readings r LEFT JOIN upload_files f ON f.reading_id = r.id',
    );
    return res.rows;
  }

  async function enrol() {
    await initializeBetweenGroupsStudy();
    return enrolParticipant();
  }

  test('should store the reading and the file', async () => {
    const { token } = await enrol();
    const reading = makeReading({ sensorType: 'Screenshot' });

    const res = await upload(token, reading);

    expect(res.statusCode).toBe(201);
    const rows = await storedRows();
    expect(rows).toHaveLength(1);
    expect(rows[0]).toMatchObject({
      local_id: reading.localId,
      sensor_type: 'Screenshot',
      filename: `${reading.localId}.jpg`,
      path: `${rows[0].enrolment_id}/${reading.localId}.jpg`,
    });
    expect(
      await readFile(path.join(Config.app.uploadLocation, rows[0].path)),
    ).toEqual(jpeg);
  });

  test('should store it once when the upload is repeated', async () => {
    const { token } = await enrol();
    const reading = makeReading();

    expect((await upload(token, reading)).statusCode).toBe(201);
    expect((await upload(token, reading)).statusCode).toBe(201);

    expect(await storedRows()).toHaveLength(1);
    expect(await storedFiles()).toEqual([`${reading.localId}.jpg`]);
  });

  test('should add the file to a reading that was uploaded without it', async () => {
    const { token } = await enrol();
    const reading = makeReading();
    await request(app)
      .post('/v1/reading/batch')
      .set({ Authorization: 'Bearer ' + token })
      .send([reading]);

    expect((await upload(token, reading)).statusCode).toBe(201);

    const rows = await storedRows();
    expect(rows).toHaveLength(1);
    expect(rows[0].filename).toBe(`${reading.localId}.jpg`);
  });

  test('should keep the files of two participants apart', async () => {
    const first = await enrol();
    const second = await enrolParticipant();
    const reading = makeReading();
    const other = Buffer.from([...jpeg, 4]);

    expect((await upload(first.token, reading)).statusCode).toBe(201);
    expect((await upload(second.token, reading, other)).statusCode).toBe(201);

    const contents = await Promise.all(
      (await storedRows()).map((r) =>
        readFile(path.join(Config.app.uploadLocation, r.path)),
      ),
    );
    expect(contents).toHaveLength(2);
    expect(contents).toEqual(expect.arrayContaining([jpeg, other]));
  });

  test('should reject invalid requests without storing anything', async () => {
    const { token } = await enrol();
    const cases: [number, () => request.Test][] = [
      [400, () => upload(token, 'not json')],
      [400, () => upload(token, makeReading({ localId: '../../evil' }))],
      [400, () => upload(token, makeReading()).field('another', 'field')],
      [415, () => upload(token, makeReading(), Buffer.from('text'))],
      [
        413,
        () =>
          upload(
            token,
            makeReading(),
            Buffer.concat([jpeg, Buffer.alloc(1024 * 1024)]),
          ),
      ],
      [
        400,
        () =>
          request(app)
            .post('/v1/reading/file')
            .set({ Authorization: 'Bearer ' + token })
            .field('reading', JSON.stringify(makeReading())),
      ],
      [
        400,
        () =>
          request(app)
            .post('/v1/reading/file')
            .set({ Authorization: 'Bearer ' + token })
            .send(makeReading()),
      ],
      [401, () => upload('invalid', makeReading())],
      [403, () => upload(unknownEnrolmentToken(), makeReading())],
    ];

    for (const [status, send] of cases) {
      expect((await send()).statusCode).toBe(status);
    }
    expect(await storedRows()).toHaveLength(0);
    expect(await storedFiles()).toHaveLength(0);
  });

  function unknownEnrolmentToken() {
    return jwt.sign(
      { role: 'participant', enrolmentId: 2_000_000_000 },
      Config.auth.jwtSecret,
    );
  }
});

test('should fetch questionnaires in a study', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const questionnaire = await request(app)
    .post(`/v1/study/${study.body.id}/questionnaire`)
    .set({ Authorization: 'Bearer ' + token })
    .send({ name: 'Questionnaire', enabled: true });

  const res = await request(app).get(
    `/v1/study/${study.body.id}/questionnaire`,
  );

  expect(res.statusCode).toBe(200);
  expect(res.body).toBeInstanceOf(Array);
  expect(res.body).toHaveLength(1);
  expect(res.body[0]).toMatchObject({ name: 'Questionnaire' });
});

test('should create a questionnaire in a study', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const res = await request(app)
    .post(`/v1/study/${study.body.id}/questionnaire`)
    .set({ Authorization: 'Bearer ' + token })
    .send({ name: 'Questionnaire', enabled: true });

  expect(res.statusCode).toBe(200);
  expect(res.body).toMatchObject({ name: 'Questionnaire' });
});

function makeAnswer() {
  const now = Date.now();
  return {
    pendingQuestionnaireId: randomUUID(),
    status: 'completed',
    lastOpenedPage: 1,
    createdTimestamp: now,
    lastUpdatedTimestamp: now,
    finishedTimestamp: now,
    notificationTrigger: null,
    answers: [
      { elementId: 1, elementName: 'answer1', value: 'answer1' },
      { elementId: 2, elementName: 'answer2', value: 'answer2' },
    ],
  };
}

async function createQuestionnaire(studyId: number) {
  const questionnaire = await request(app)
    .post(`/v1/study/${studyId}/questionnaire`)
    .set({ Authorization: 'Bearer ' + generateAdminToken() })
    .send({ name: 'Questionnaire', enabled: true });
  expect(questionnaire.statusCode).toBe(200);
  return questionnaire.body as { id: number };
}

test('should create answers for questionnaire', async () => {
  await initializeBetweenGroupsStudy();
  const { token, studyId } = await enrolParticipant();
  const questionnaire = await createQuestionnaire(studyId);

  const res = await request(app)
    .post(`/v1/study/${studyId}/questionnaire/${questionnaire.id}/answer`)
    .set({ Authorization: 'Bearer ' + token })
    .send(makeAnswer());

  expect(res.statusCode).toBe(200);
  expect(res.body).toMatchObject({ status: 'created' });
});

test('should add elements to a questionnaire', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const questionnaire = await request(app)
    .post(`/v1/study/${study.body.id}/questionnaire`)
    .set({ Authorization: 'Bearer ' + token })
    .send({ name: 'Questionnaire', enabled: true });

  const element = await request(app)
    .post(
      `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}/element`,
    )
    .set({ Authorization: 'Bearer ' + token })
    .send({
      type: 'text_view',
      configuration: { content: 'Please enter your name' },
      step: 1,
      displayGroup: 0,
      position: 1,
      name: 'text',
      required: true,
    });

  const res = await request(app).get(
    `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}`,
  );

  expect(res.statusCode).toBe(200);
  expect(res.body.questionnaire).toMatchObject({ name: 'Questionnaire' });
  expect(res.body.elements).toBeInstanceOf(Array);
  expect(res.body.elements).toHaveLength(1);
  expect(res.body.elements[0]).toMatchObject({
    name: 'text',
    type: 'text_view',
    configuration: { content: 'Please enter your name' },
    required: true,
  });
});

test('should add a trigger to a questionnaire', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const questionnaire = await request(app)
    .post(`/v1/study/${study.body.id}/questionnaire`)
    .set({ Authorization: 'Bearer ' + token })
    .send({ name: 'Questionnaire', enabled: true });

  const trigger = await request(app)
    .post(
      `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}/trigger`,
    )
    .set({ Authorization: 'Bearer ' + token })
    .send({
      type: 'event',
      configuration: { eventName: 'end_logged_interaction' },
      validDuration: 0,
      enabled: true,
    });

  const res = await request(app).get(
    `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}`,
  );

  expect(res.statusCode).toBe(200);
  expect(res.body.questionnaire).toMatchObject({ name: 'Questionnaire' });
  expect(res.body.triggers).toBeInstanceOf(Array);
  expect(res.body.triggers).toHaveLength(1);
  expect(res.body.triggers[0]).toMatchObject({
    type: 'event',
    configuration: { eventName: 'end_logged_interaction' },
  });
});

test('should update a questionnaire element', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const questionnaire = await request(app)
    .post(`/v1/study/${study.body.id}/questionnaire`)
    .set({ Authorization: 'Bearer ' + token })
    .send({ name: 'Questionnaire', enabled: true });

  const element = await request(app)
    .post(
      `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}/element`,
    )
    .set({ Authorization: 'Bearer ' + token })
    .send({
      type: 'text_view',
      configuration: { content: 'Please enter your name' },
      step: 1,
      displayGroup: 0,
      position: 1,
      name: 'text',
      required: true,
    });

  const res = await request(app)
    .put(
      `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}/element/${element.body.id}`,
    )
    .set({ Authorization: 'Bearer ' + token })
    .send({
      type: 'text_view',
      configuration: { content: 'Please enter your age' },
      step: 1,
      displayGroup: 0,
      position: 1,
      name: 'text',
      required: false,
    });

  expect(res.statusCode).toBe(200);
  expect(res.body).toMatchObject({
    type: 'text_view',
    configuration: { content: 'Please enter your age' },
    required: false,
  });
});

test('should delete a questionnaire element', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const questionnaire = await request(app)
    .post(`/v1/study/${study.body.id}/questionnaire`)
    .set({ Authorization: 'Bearer ' + token })
    .send({ name: 'Questionnaire', enabled: true });

  const element = await request(app)
    .post(
      `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}/element`,
    )
    .set({ Authorization: 'Bearer ' + token })
    .send({
      type: 'text_view',
      configuration: { content: 'Please enter your name' },
      step: 1,
      displayGroup: 0,
      position: 1,
      name: 'text',
      required: true,
    });

  const res = await request(app)
    .delete(
      `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}/element/${element.body.id}`,
    )
    .set({ Authorization: 'Bearer ' + token });

  expect(res.statusCode).toBe(204);
});

test('should delete a questionnaire trigger', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const questionnaire = await request(app)
    .post(`/v1/study/${study.body.id}/questionnaire`)
    .set({ Authorization: 'Bearer ' + token })
    .send({ name: 'Questionnaire', enabled: true });

  const trigger = await request(app)
    .post(
      `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}/trigger`,
    )
    .set({ Authorization: 'Bearer ' + token })
    .send({
      type: 'event',
      configuration: { eventName: 'end_logged_interaction' },
      validDuration: 0,
      enabled: true,
    });

  const res = await request(app)
    .delete(
      `/v1/study/${study.body.id}/questionnaire/${questionnaire.body.id}/trigger/${trigger.body.id}`,
    )
    .set({ Authorization: 'Bearer ' + token });

  expect(res.statusCode).toBe(204);
});

// completion tests

async function createStudyWithGroup(
  enrolmentKey: string,
  completionTracking: Record<string, unknown> | null,
) {
  const token = generateAdminToken();

  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send({ ...dummyStudy, enrolmentKey });
  expect(study.statusCode).toBe(200);

  const group = await request(app)
    .post(`/v1/study/${study.body.id}/group`)
    .set({ Authorization: 'Bearer ' + token })
    .send({
      internalName: 'testGroup',
      allocationOrder: 0,
      phases: [
        {
          internalName: 'baseline',
          fromDay: 0,
          durationDays: 7,
          interactionWidgetStrategy: 'Disabled',
          sensorSettings: noSensorSettings,
        },
      ],
    });
  expect(group.statusCode).toBe(200);

  if (completionTracking) {
    const updated = await request(app)
      .put(`/v1/study/${study.body.id}`)
      .set({ Authorization: 'Bearer ' + token })
      .send({ ...study.body, completionTracking });
    expect(updated.statusCode).toBe(200);
  }

  return study.body as { id: number };
}

async function uploadReadings(token: string, timestamps: number[]) {
  const res = await request(app)
    .post('/v1/reading/batch')
    .set({ Authorization: 'Bearer ' + token })
    .send(timestamps.map((timestamp) => makeReading({ timestamp })));
  expect(res.statusCode).toBe(200);
}

async function getCompletion(token: string) {
  return request(app)
    .get('/v1/completion')
    .set({ Authorization: 'Bearer ' + token });
}

const DAY_MS = 24 * 60 * 60 * 1000;

test('should test completion endpoint with sensor data tracking', async () => {
  await createStudyWithGroup('completion-test-key', {
    none: [{ type: 'PassiveSensingParticipationDays', value: 0 }],
    oneDay: [{ type: 'PassiveSensingParticipationDays', value: 1 }],
  });
  const { token } = await enrolParticipant('completion-test-key');

  const before = await getCompletion(token);
  expect(before.statusCode).toBe(200);
  expect(before.body).toEqual({ none: true, oneDay: false });

  await uploadReadings(token, [Date.now()]);

  const after = await getCompletion(token);
  expect(after.statusCode).toBe(200);
  expect(after.body).toEqual({ none: true, oneDay: true });
});

test('should test completion endpoint with multiple sensor readings on same day', async () => {
  await createStudyWithGroup('multi-day-test-key', {
    twoDaysOfSensorData: [
      { type: 'PassiveSensingParticipationDays', value: 2 },
    ],
  });
  const { token } = await enrolParticipant('multi-day-test-key');

  // several readings on the same day count as one day
  const now = Date.now();
  await uploadReadings(token, [now, now]);

  const afterOneDay = await getCompletion(token);
  expect(afterOneDay.statusCode).toBe(200);
  expect(afterOneDay.body.twoDaysOfSensorData).toBe(false);

  await uploadReadings(token, [now - DAY_MS]);

  const afterTwoDays = await getCompletion(token);
  expect(afterTwoDays.statusCode).toBe(200);
  expect(afterTwoDays.body.twoDaysOfSensorData).toBe(true);
});

test('should fail completion endpoint when completion tracking is not enabled', async () => {
  await createStudyWithGroup('no-completion-key', null);
  const { token } = await enrolParticipant('no-completion-key');

  const res = await getCompletion(token);

  expect(res.statusCode).toBe(400);
  expect(res.body.error).toBe(
    'Completion tracking is not enabled for this study',
  );
});

// input validation and error handling

test.each([
  '/v1/study/abc/questionnaire',
  '/v1/study/1/questionnaire/99999999999',
  '/v1/study/1/questionnaire/abc',
  '/v1/study/99999999999',
])('should reject invalid ids in %s', async (path) => {
  const res = await request(app).get(path);

  expect(res.statusCode).toBe(400);
});

test('should fetch a study by enrolment key', async () => {
  await initializeBetweenGroupsStudy();

  const res = await request(app).get('/v1/study/key');

  expect(res.statusCode).toBe(200);
  expect(res.body).toMatchObject({ name: 'name' });
});

describe('content extraction config', () => {
  const contentExtraction = {
    model: { sha256: 'ab'.repeat(32), sizeBytes: 2588147712 },
    packages: [
      { packageName: 'com.instagram.android', hint: 'App-specific notes:\n' },
      { packageName: 'com.zhiliaoapp.musically', hint: null },
    ],
  };

  async function createStudy(body: object) {
    return request(app)
      .post('/v1/study')
      .set({ Authorization: 'Bearer ' + generateAdminToken() })
      .send(body);
  }

  test('should return it with the study, with sampleRate 1 by default', async () => {
    const created = await createStudy({ ...dummyStudy, contentExtraction });
    expect(created.statusCode).toBe(200);

    const res = await request(app).get(`/v1/study/${created.body.id}`);
    expect(res.body.contentExtraction).toEqual({
      ...contentExtraction,
      sampleRate: 1,
    });
  });

  test('should be null for studies without it', async () => {
    const created = await createStudy(dummyStudy);

    const res = await request(app).get(`/v1/study/${created.body.id}`);
    expect(res.body.contentExtraction).toBeNull();
  });

  test.each([
    [
      'a model hash that is not SHA-256 hex',
      { model: { sha256: 'AB12', sizeBytes: 1 } },
    ],
    ['no packages', { packages: [] }],
    [
      'duplicate package names',
      {
        packages: [
          { packageName: 'com.instagram.android', hint: null },
          { packageName: 'com.instagram.android', hint: 'other' },
        ],
      },
    ],
    ['a sample rate of 0', { sampleRate: 0 }],
    ['a sample rate above 1', { sampleRate: 1.5 }],
    ['a non-positive minSnapshotsPerAppPerDay', { minSnapshotsPerAppPerDay: 0 }],
    ['a non-positive maxSnapshotsPerAppPerDay', { maxSnapshotsPerAppPerDay: -5 }],
    [
      'maxSnapshotsPerAppPerDay below minSnapshotsPerAppPerDay',
      { minSnapshotsPerAppPerDay: 200, maxSnapshotsPerAppPerDay: 100 },
    ],
  ])('should reject %s', async (_, change) => {
    const res = await createStudy({
      ...dummyStudy,
      contentExtraction: { ...contentExtraction, ...change },
    });
    expect(res.statusCode).toBe(400);
  });

  test('should accept and return optional daily per-app snapshot bounds', async () => {
    const created = await createStudy({
      ...dummyStudy,
      contentExtraction: {
        ...contentExtraction,
        sampleRate: 0.1,
        minSnapshotsPerAppPerDay: 100,
        maxSnapshotsPerAppPerDay: 400,
      },
    });
    expect(created.statusCode).toBe(200);

    const res = await request(app).get(`/v1/study/${created.body.id}`);
    expect(res.body.contentExtraction).toEqual({
      ...contentExtraction,
      sampleRate: 0.1,
      minSnapshotsPerAppPerDay: 100,
      maxSnapshotsPerAppPerDay: 400,
    });
  });

  test('should be replaced by an update, and removed without it', async () => {
    const created = await createStudy({ ...dummyStudy, contentExtraction });
    const put = (body: object) =>
      request(app)
        .put(`/v1/study/${created.body.id}`)
        .set({ Authorization: 'Bearer ' + generateAdminToken() })
        .send(body);

    const updated = await put({
      ...dummyStudy,
      contentExtraction: { ...contentExtraction, sampleRate: 0.25 },
    });
    expect(updated.statusCode).toBe(200);
    expect(updated.body.contentExtraction.sampleRate).toBe(0.25);

    const removed = await put(dummyStudy);
    expect(removed.statusCode).toBe(200);
    expect(removed.body.contentExtraction).toBeNull();
  });
});

describe('content extraction model download', () => {
  // a stand-in for the model, stored under its real hash
  const model = randomBytes(64 * 1024);
  const sha256 = createHash('sha256').update(model).digest('hex');
  const url = `/v1/content-extraction/model/${sha256}`;
  const originalLocation = Config.app.modelLocation;

  beforeAll(async () => {
    Config.app.modelLocation = await mkdtemp(path.join(tmpdir(), 'models-'));
    await writeFile(
      path.join(Config.app.modelLocation, `${sha256}.litertlm`),
      model,
    );
  });

  afterAll(async () => {
    await rm(Config.app.modelLocation, { recursive: true });
    Config.app.modelLocation = originalLocation;
  });

  const participantToken = () =>
    jwt.sign({ role: 'participant', enrolmentId: 1 }, Config.auth.jwtSecret, {
      expiresIn: '1d',
    });

  // the body as bytes, whatever the content type
  const download = (path: string, headers: Record<string, string> = {}) =>
    request(app)
      .get(path)
      .set({ Authorization: 'Bearer ' + participantToken(), ...headers })
      .buffer(true)
      .parse((res, callback) => {
        const chunks: Buffer[] = [];
        res.on('data', (chunk: Buffer) => chunks.push(chunk));
        res.on('end', () => callback(null, Buffer.concat(chunks)));
      });

  test('should require a token', async () => {
    const res = await request(app).get(url);
    expect(res.statusCode).toBe(401);
  });

  test('should reject anything but a SHA-256 as the name', async () => {
    const res = await download('/v1/content-extraction/model/..%2Fsecret');
    expect(res.statusCode).toBe(400);
  });

  test('should answer 404 for a model it does not have', async () => {
    const res = await download(
      `/v1/content-extraction/model/${'0'.repeat(64)}`,
    );
    expect(res.statusCode).toBe(404);
  });

  test('should send the whole file', async () => {
    const res = await download(url);
    expect(res.statusCode).toBe(200);
    expect(res.headers['accept-ranges']).toBe('bytes');
    expect(res.headers['cache-control']).toContain('private');
    expect(Buffer.compare(res.body, model)).toBe(0);
  });

  test('should send the rest of the file for a range, to resume', async () => {
    const res = await download(url, { Range: 'bytes=1000-' });
    expect(res.statusCode).toBe(206);
    expect(res.headers['content-range']).toBe(
      `bytes 1000-${model.length - 1}/${model.length}`,
    );
    expect(Buffer.compare(res.body, model.subarray(1000))).toBe(0);
  });
});

test('should reject malformed JSON with a JSON error', async () => {
  const res = await request(app)
    .post('/v1/enrolment')
    .set('Content-Type', 'application/json')
    .send('{"enrolmentKey": ');

  expect(res.statusCode).toBe(400);
  expect(res.body).toHaveProperty('error');
});

test('should answer internal errors with 500 without leaking details', async () => {
  const repositories = initializeRepositories(pool, mockObservability);
  const failingStudyRepository = Object.create(repositories.study);
  failingStudyRepository.getStudyById = async () => {
    throw new DatabaseError('secret connection detail');
  };
  const failingApp = makeExpressApp(
    pool,
    { ...repositories, study: failingStudyRepository },
    mockObservability,
  );

  const res = await request(failingApp).get('/v1/study/1');

  expect(res.statusCode).toBe(500);
  expect(res.body).toEqual({ error: 'Internal server error' });
});

// token lifetime

const DAY_SECONDS = 24 * 60 * 60;

test('should issue participant tokens valid for twice the study duration', async () => {
  await initializeBetweenGroupsStudy();
  const { token } = await enrolParticipant();

  const decoded = jwt.decode(token) as jwt.JwtPayload;

  expect(decoded.iat).toBeLessThanOrEqual(Math.ceil(Date.now() / 1000));
  expect(decoded.exp! - decoded.iat!).toBe(
    dummyStudy.durationDays * 2 * DAY_SECONDS,
  );
});

test('should fall back to 60 days for studies without a duration', () => {
  expect(tokenLifetimeDays({ durationDays: 0 })).toBe(60);
  expect(tokenLifetimeDays({ durationDays: 14 })).toBe(28);
});

test('should reject legacy tokens with a millisecond iat', async () => {
  await initializeBetweenGroupsStudy();
  await enrolParticipant();

  // how tokens were issued before wave 2
  const legacyToken = jwt.sign(
    { role: 'participant', enrolmentId: 1, iat: Date.now() },
    Config.auth.jwtSecret,
    { expiresIn: '30d' },
  );

  const res = await request(app)
    .get('/v2/enrolment')
    .set({ Authorization: 'Bearer ' + legacyToken });

  expect(res.statusCode).toBe(401);
});

test('should reject tokens signed with another algorithm', async () => {
  const token = jwt.sign({ role: 'admin' }, Config.auth.jwtSecret, {
    algorithm: 'HS512',
    expiresIn: '1d',
  });

  const res = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  expect(res.statusCode).toBe(401);
});

// rate limiting

async function withRateLimits(
  limits: Partial<typeof Config.rateLimit>,
  fn: () => Promise<void>,
) {
  const original = { ...Config.rateLimit };
  Object.assign(Config.rateLimit, limits);
  try {
    await fn();
  } finally {
    Object.assign(Config.rateLimit, original);
  }
}

test('should rate limit enrolments across API versions', async () => {
  await withRateLimits({ enrolmentsPerHour: 2 }, async () => {
    const limitedApp = makeExpressApp(
      pool,
      initializeRepositories(pool, mockObservability),
      mockObservability,
    );
    await initializeBetweenGroupsStudy();

    const enrol = (version: string) =>
      request(limitedApp)
        .post(`/${version}/enrolment`)
        .send({ enrolmentKey: 'key', source: null });

    expect((await enrol('v1')).statusCode).toBe(200);
    expect((await enrol('v2')).statusCode).toBe(200);

    const limited = await enrol('v1');
    expect(limited.statusCode).toBe(429);
    expect(limited.body).toEqual({
      error: 'Too many requests',
      code: 'rate_limited',
    });
  });
});

test('should rate limit study lookups by key but not by id', async () => {
  await withRateLimits({ studyKeyLookupsPerHour: 1 }, async () => {
    const limitedApp = makeExpressApp(
      pool,
      initializeRepositories(pool, mockObservability),
      mockObservability,
    );

    expect((await request(limitedApp).get('/v1/study/key')).statusCode).toBe(
      404,
    );
    expect((await request(limitedApp).get('/v1/study/other')).statusCode).toBe(
      429,
    );
    expect((await request(limitedApp).get('/v1/study/1')).statusCode).toBe(404);
    expect((await request(limitedApp).get('/v1/study/2')).statusCode).toBe(404);
  });
});

test('should rate limit by the client IP forwarded by a local proxy', async () => {
  await withRateLimits({ studyKeyLookupsPerHour: 1 }, async () => {
    const limitedApp = makeExpressApp(
      pool,
      initializeRepositories(pool, mockObservability),
      mockObservability,
    );

    // requests from supertest arrive from loopback, like from nginx
    const lookup = (clientIp: string) =>
      request(limitedApp).get('/v1/study/key').set('X-Forwarded-For', clientIp);

    expect((await lookup('203.0.113.1')).statusCode).toBe(404);
    expect((await lookup('203.0.113.1')).statusCode).toBe(429);
    expect((await lookup('203.0.113.2')).statusCode).toBe(404);
  });
});

// queued sensor reading ingestion

function makeAppWithQueue(add: (...args: unknown[]) => Promise<unknown>) {
  const queue = { add } as unknown as Queue<SensorReadingJobData>;
  return makeExpressApp(
    pool,
    initializeRepositories(pool, mockObservability),
    mockObservability,
    queue,
  );
}

test('should queue every batch under its own job id', async () => {
  const add = jest.fn(
    async (name: unknown, data: unknown, opts: { jobId: string }) => ({
      id: opts.jobId,
    }),
  );
  const queuedApp = makeAppWithQueue(add as never);
  await initializeBetweenGroupsStudy();
  const { token } = await enrolParticipant();

  const upload = () =>
    request(queuedApp)
      .post('/v1/reading/batch')
      .set({ Authorization: 'Bearer ' + token })
      .send([makeReading()]);
  // two batches arriving within the same millisecond
  const now = jest.spyOn(Date, 'now').mockReturnValue(1_700_000_000_000);
  const [first, second] = await Promise.all([upload(), upload()]);
  now.mockRestore();

  expect(first.statusCode).toBe(202);
  expect(second.statusCode).toBe(202);
  expect(first.body.jobId).not.toBe(second.body.jobId);
  expect(add).toHaveBeenCalledTimes(2);
});

test('should answer 503 when the queue rejects a batch', async () => {
  const queuedApp = makeAppWithQueue(async () => {
    throw new Error('OOM command not allowed when used memory > maxmemory');
  });
  await initializeBetweenGroupsStudy();
  const { token } = await enrolParticipant();

  const res = await request(queuedApp)
    .post('/v1/reading/batch')
    .set({ Authorization: 'Bearer ' + token })
    .send([makeReading()]);

  expect(res.statusCode).toBe(503);
});

test('should reject request bodies over the size limit with 413', async () => {
  await initializeBetweenGroupsStudy();
  const { token } = await enrolParticipant();

  const res = await request(app)
    .post('/v1/reading/batch')
    .set({ Authorization: 'Bearer ' + token })
    .send([makeReading({ data: 'x'.repeat(3 * 1024 * 1024) })]);

  expect(res.statusCode).toBe(413);
  expect(res.body).toHaveProperty('error');
});

test('should reject batches with more than 1000 readings', async () => {
  await initializeBetweenGroupsStudy();
  const { token } = await enrolParticipant();

  const res = await request(app)
    .post('/v1/reading/batch')
    .set({ Authorization: 'Bearer ' + token })
    .send(Array.from({ length: 1001 }, () => makeReading()));

  expect(res.statusCode).toBe(400);
});

// answers are bound to the participant's study

test("should reject answers to another study's questionnaire", async () => {
  await initializeBetweenGroupsStudy();
  const { token } = await enrolParticipant();
  const otherStudy = await createStudyWithGroup('other-key', null);
  const otherQuestionnaire = await createQuestionnaire(otherStudy.id);

  const res = await request(app)
    .post(
      `/v1/study/${otherStudy.id}/questionnaire/${otherQuestionnaire.id}/answer`,
    )
    .set({ Authorization: 'Bearer ' + token })
    .send(makeAnswer());

  expect(res.statusCode).toBe(403);
  const answers = await pool.query('SELECT id FROM esm_answers');
  expect(answers.rows).toHaveLength(0);
});

test('should reject answers from tokens without an enrolment', async () => {
  await initializeBetweenGroupsStudy();
  const { studyId } = await enrolParticipant();
  const questionnaire = await createQuestionnaire(studyId);

  const res = await request(app)
    .post(`/v1/study/${studyId}/questionnaire/${questionnaire.id}/answer`)
    .set({ Authorization: 'Bearer ' + generateAdminToken() })
    .send(makeAnswer());

  expect(res.statusCode).toBe(403);
});

// group allocation

test('should allocate groups by allocation order, not creation order', async () => {
  const token = generateAdminToken();
  const study = await request(app)
    .post('/v1/study')
    .set({ Authorization: 'Bearer ' + token })
    .send(dummyStudy);

  const createGroup = (allocationOrder: number, strategy: string) =>
    request(app)
      .post(`/v1/study/${study.body.id}/group`)
      .set({ Authorization: 'Bearer ' + token })
      .send({
        internalName: `group${allocationOrder}`,
        allocationOrder,
        phases: [
          {
            internalName: 'phase',
            fromDay: 0,
            durationDays: 7,
            interactionWidgetStrategy: strategy,
            sensorSettings: noSensorSettings,
          },
        ],
      });

  // created in reverse allocation order
  await createGroup(1, 'Bucketed');
  await createGroup(0, 'Disabled');

  const first = await enrolParticipant();
  const second = await enrolParticipant();

  expect(first.phases[0].interactionWidgetStrategy).toBe('Disabled');
  expect(second.phases[0].interactionWidgetStrategy).toBe('Bucketed');
});

test('should count each completed questionnaire once for EMA completion', async () => {
  await createStudyWithGroup('ema-completion-key', {
    twoEmas: [{ type: 'EMAAnswered', value: 2 }],
  });
  const { token, studyId } = await enrolParticipant('ema-completion-key');
  const questionnaire = await createQuestionnaire(studyId);

  const upload = (answer: object) =>
    request(app)
      .post(`/v1/study/${studyId}/questionnaire/${questionnaire.id}/answer`)
      .set({ Authorization: 'Bearer ' + token })
      .send(answer);

  // the app re-uploads stored questionnaires daily, whatever their status
  const first = makeAnswer();
  await upload({ ...first, status: 'pending', finishedTimestamp: null });
  await upload({ ...first, status: 'pending', finishedTimestamp: null });
  await upload(first);
  await upload(first);

  const afterOne = await getCompletion(token);
  expect(afterOne.body).toEqual({ twoEmas: false });

  await upload(makeAnswer());

  const afterTwo = await getCompletion(token);
  expect(afterTwo.body).toEqual({ twoEmas: true });

  // the upload history itself is kept
  const rows = await pool.query('SELECT id FROM esm_answers');
  expect(rows.rows.length).toBeGreaterThan(2);
});
