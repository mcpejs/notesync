import http from "k6/http";
import { check } from "k6";
import { Trend } from "k6/metrics";

const BASE_URL = __ENV.BASE_URL || "http://127.0.0.1:18081";
const TOKENS = JSON.parse(open(__ENV.TOKENS_FILE)).tokens;
const VUS = Number(__ENV.VUS || 50);

const readTrend = new Trend("read_ms", true);
const writeTrend = new Trend("write_ms", true);

export const options = {
  vus: VUS,
  duration: __ENV.DURATION || "30s",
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

// 각 VU(user_id = 2..VUS+1)마다 자기 전용 문서를 1개 만들어 충돌 없이 201 저장을 측정
export function setup() {
  const docs = {};
  for (let i = 0; i < VUS; i++) {
    const uid = (i % 50) + 2;
    if (docs[uid]) continue;
    const res = http.post(
      `${BASE_URL}/documents`,
      JSON.stringify({ title: `k6 bench doc user ${uid}` }),
      jsonHeaders(uid)
    );
    if (res.status !== 201) {
      throw new Error(`setup create doc failed for uid=${uid}: ${res.status} ${res.body}`);
    }
    docs[uid] = res.json("id");
  }
  return { docs };
}

// VU별 마지막 저장 버전 ID 추적 (각 VU가 고유 user_id를 쓸 때 409 없이 정상 201 저장)
const vuState = {};

export default function (data) {
  const uid = ((__VU - 1) % 50) + 2;
  const r = Math.random();

  if (r < 0.80) {
    // 읽기 80%: 목록 조회(헤비 유저 1 포함) + 검색
    const readUid = Math.random() < 0.3 ? 1 : uid;
    const url =
      Math.random() < 0.75
        ? `${BASE_URL}/documents?size=20`
        : `${BASE_URL}/documents?q=${encodeURIComponent("회의록")}&size=20`;
    const res = http.get(url, { headers: { Authorization: `Bearer ${TOKENS[String(readUid)]}` } });
    readTrend.add(res.timings.duration);
    check(res, { "read 200": (x) => x.status === 200 });
  } else {
    // 쓰기 20%: 버전 저장 (문단 3개, 일부는 기존 문단 재사용, 일부는 새 문단)
    const docId = data.docs[uid];
    const baseVersionId = vuState[uid] !== undefined ? vuState[uid] : null;
    const content = `공통 헤더 문단 user-${uid}\n\n수정 본문 iter-${__ITER} ts-${Date.now()}\n\n공통 푸터 문단`;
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
}
