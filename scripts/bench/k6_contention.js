import http from "k6/http";
import { check } from "k6";
import { Counter } from "k6/metrics";

const BASE_URL = __ENV.BASE_URL || "http://127.0.0.1:18081";
const TOKENS = JSON.parse(open(__ENV.TOKENS_FILE)).tokens;
const CONTENTION_UID = 60;

const saved201 = new Counter("status_201");
const conflict409 = new Counter("status_409");
const server5xx = new Counter("status_5xx");

export const options = {
  vus: Number(__ENV.VUS || 10),
  duration: __ENV.DURATION || "15s",
  thresholds: {
    status_5xx: ["count==0"],
  },
};

function uuid() {
  return "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    const v = c === "x" ? r : (r & 0x3) | 0x8;
    return v.toString(16);
  });
}

function jsonHeaders(extra = {}) {
  return {
    headers: Object.assign(
      {
        Authorization: `Bearer ${TOKENS[String(CONTENTION_UID)]}`,
        "Content-Type": "application/json",
      },
      extra
    ),
  };
}

export function setup() {
  const createRes = http.post(
    `${BASE_URL}/documents`,
    JSON.stringify({ title: "k6 contention doc" }),
    jsonHeaders()
  );
  if (createRes.status !== 201) {
    throw new Error(`setup create failed: ${createRes.status} ${createRes.body}`);
  }
  const docId = createRes.json("id");
  const v1Res = http.post(
    `${BASE_URL}/documents/${docId}/versions`,
    JSON.stringify({ baseVersionId: null, content: "초기 내용" }),
    jsonHeaders({ "Idempotency-Key": uuid() })
  );
  if (v1Res.status !== 201) {
    throw new Error(`setup v1 failed: ${v1Res.status} ${v1Res.body}`);
  }
  return { docId, v1Id: v1Res.json("id") };
}

export default function (data) {
  // 일부러 낡은 v1Id를 기준으로 동시 저장 -> 첫 1건은 201, 나머지는 모두 409 충돌 사본, 500은 0건이어야 함
  const res = http.post(
    `${BASE_URL}/documents/${data.docId}/versions`,
    JSON.stringify({
      baseVersionId: data.v1Id,
      content: `동시 수정 vu-${__VU} iter-${__ITER}`,
    }),
    jsonHeaders({ "Idempotency-Key": uuid() })
  );
  if (res.status === 201) saved201.add(1);
  else if (res.status === 409) conflict409.add(1);
  else if (res.status >= 500) server5xx.add(1);

  check(res, {
    "201 or 409 (no 5xx)": (x) => x.status === 201 || x.status === 409,
  });
}
