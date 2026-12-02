import http from "k6/http";
import { check } from "k6";
import { Trend } from "k6/metrics";

const BASE_URL = __ENV.BASE_URL || "http://127.0.0.1:18081";
const TOKENS = JSON.parse(open(__ENV.TOKENS_FILE)).tokens;
const VUS = Number(__ENV.VUS || 50);

const writeTrend = new Trend("write_multi_ms", true);

export const options = {
  vus: VUS,
  duration: __ENV.DURATION || "20s",
  thresholds: {
    http_req_failed: ["rate<0.01"],
  },
};

function uuid() {
  return "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    const v = c === "x" ? r : (r & 0x3) | 0x8;
    return v.toString(16);
  });
}

function jsonHeaders(uid, extra = {}) {
  return {
    headers: Object.assign(
      {
        Authorization: `Bearer ${TOKENS[String(uid)]}`,
        "Content-Type": "application/json",
      },
      extra
    ),
  };
}

// 서로 다른 50명 유저(user_id=2..51)가 각자 자기 문서에 동시 쓰기 (락 경합 없음)
export function setup() {
  const docs = {};
  for (let i = 0; i < VUS; i++) {
    const uid = (i % 50) + 2;
    if (docs[uid]) continue;
    const res = http.post(
      `${BASE_URL}/documents`,
      JSON.stringify({ title: `k6 multi write doc user ${uid}` }),
      jsonHeaders(uid)
    );
    if (res.status !== 201) {
      throw new Error(`setup create doc failed for uid=${uid}: ${res.status} ${res.body}`);
    }
    docs[uid] = res.json("id");
  }
  return { docs };
}

const vuState = {};

export default function (data) {
  const uid = ((__VU - 1) % 50) + 2;
  const docId = data.docs[uid];
  const baseVersionId = vuState[uid] !== undefined ? vuState[uid] : null;
  const content = `공통 헤더 user-${uid}\n\n본문 iter-${__ITER} ts-${Date.now()}\n\n공통 푸터`;

  const res = http.post(
    `${BASE_URL}/documents/${docId}/versions`,
    JSON.stringify({ baseVersionId, content }),
    jsonHeaders(uid, { "Idempotency-Key": uuid() })
  );
  writeTrend.add(res.timings.duration);
  if (res.status === 201) {
    vuState[uid] = res.json("id");
  }
  check(res, { "write 201": (x) => x.status === 201 });
}
