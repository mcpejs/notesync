const TOKEN_KEY = "notesync_token";

const state = {
  token: sessionStorage.getItem(TOKEN_KEY),
  authMode: "login",
  user: null,
  docs: [],
  docsNextCursor: null,
  docsHasNext: false,
  searchQuery: "",
  selectedDoc: null,
  savedContent: "",
  versions: [],
  versionsNextCursor: null,
  versionsHasNext: false,
  selectedVersion: null,
  previewMode: false,
  lastConflictCopyId: null,
  deleteConfirmTimer: null,
};

const $ = (id) => document.getElementById(id);

function genUuid() {
  if (crypto && crypto.randomUUID) return crypto.randomUUID();
  return "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    return (c === "x" ? r : (r & 0x3) | 0x8).toString(16);
  });
}

function fmtTime(iso) {
  if (!iso) return "";
  return iso.replace("T", " ").slice(0, 16);
}

function escapeHtml(str) {
  return str
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function renderMarkdown(md) {
  const lines = escapeHtml(md || "").split("\n");
  return lines
    .map((line) => {
      if (line.startsWith("### ")) return `<h3>${inlineMd(line.slice(4))}</h3>`;
      if (line.startsWith("## ")) return `<h2>${inlineMd(line.slice(3))}</h2>`;
      if (line.startsWith("# ")) return `<h1>${inlineMd(line.slice(2))}</h1>`;
      if (line.startsWith("- ")) return `<p>• ${inlineMd(line.slice(2))}</p>`;
      if (line.trim() === "") return "<br/>";
      return `<p>${inlineMd(line)}</p>`;
    })
    .join("");
}

function inlineMd(text) {
  return text
    .replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>")
    .replace(/`([^`]+)`/g, "<code>$1</code>");
}

function setStatus(msg, isError = false) {
  const el = $("status-msg");
  el.textContent = msg;
  el.classList.toggle("is-error", isError);
}

function updateDirtyState() {
  if (!state.selectedDoc) {
    $("dirty-indicator").classList.add("hidden");
    return;
  }
  const isDirty = $("editor-textarea").value !== state.savedContent;
  $("dirty-indicator").classList.toggle("hidden", !isDirty);
}

function resetDeleteConfirm() {
  if (state.deleteConfirmTimer) {
    clearTimeout(state.deleteConfirmTimer);
    state.deleteConfirmTimer = null;
  }
  const btn = $("delete-btn");
  btn.classList.remove("confirming");
  btn.textContent = "삭제";
}

async function withBusy(btn, busyLabel, fn) {
  if (!btn || btn.disabled) return;
  const originalHtml = btn.innerHTML;
  btn.disabled = true;
  if (busyLabel) btn.textContent = busyLabel;
  try {
    return await fn();
  } finally {
    btn.disabled = false;
    btn.innerHTML = originalHtml;
  }
}

async function api(path, options = {}) {
  const headers = Object.assign({}, options.headers || {});
  if (state.token) headers["Authorization"] = `Bearer ${state.token}`;
  if (options.body && !headers["Content-Type"]) {
    headers["Content-Type"] = "application/json";
  }

  const res = await fetch(path, { ...options, headers });
  if (res.status === 401 && state.token && !path.startsWith("/auth/")) {
    logout("세션이 만료되었습니다. 다시 로그인해 주세요.");
    throw new Error("UNAUTHORIZED");
  }
  const text = await res.text();
  let data = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = { message: text };
    }
  }
  return { status: res.status, ok: res.ok, data };
}

function showAuth(errorMsg = "") {
  $("auth-view").classList.remove("hidden");
  $("app-view").classList.add("hidden");
  const errEl = $("auth-error");
  if (errorMsg) {
    errEl.textContent = errorMsg;
    errEl.classList.remove("hidden");
  } else {
    errEl.classList.add("hidden");
  }
}

function showApp() {
  $("auth-view").classList.add("hidden");
  $("app-view").classList.remove("hidden");
}

function logout(msg = "") {
  state.token = null;
  state.user = null;
  state.selectedDoc = null;
  state.savedContent = "";
  resetDeleteConfirm();
  sessionStorage.removeItem(TOKEN_KEY);
  showAuth(msg);
}

async function enterApp(token) {
  state.token = token;
  sessionStorage.setItem(TOKEN_KEY, token);
  const me = await api("/users/me");
  if (!me.ok) {
    logout("사용자 정보를 불러올 수 없습니다.");
    return;
  }
  state.user = me.data;
  $("user-badge").textContent = `${me.data.name} (${me.data.email})`;
  showApp();
  await loadDocuments(true);
  if (state.docs.length > 0) {
    await selectDocument(state.docs[0].id);
  }
}

async function loadDocuments(reset = true) {
  const params = new URLSearchParams({ size: "20" });
  if (state.searchQuery) params.set("q", state.searchQuery);
  if (!reset && state.docsNextCursor) params.set("cursor", state.docsNextCursor);

  const res = await api(`/documents?${params.toString()}`);
  if (!res.ok) return;

  state.docs = reset ? res.data.items : state.docs.concat(res.data.items);
  state.docsNextCursor = res.data.nextCursor;
  state.docsHasNext = res.data.hasNext;
  renderDocList();
}

function renderDocList() {
  const list = $("doc-list");
  list.innerHTML = "";
  $("doc-count").textContent = state.docsHasNext ? `${state.docs.length}+` : String(state.docs.length);

  if (state.docs.length === 0) {
    const li = document.createElement("li");
    li.className = "list-empty";
    li.textContent = state.searchQuery ? "일치하는 노트가 없습니다." : "아직 노트가 없습니다.";
    list.appendChild(li);
  } else {
    for (const doc of state.docs) {
      const li = document.createElement("li");
      const btn = document.createElement("button");
      const isActive = Boolean(state.selectedDoc && state.selectedDoc.id === doc.id);
      btn.type = "button";
      btn.className = "doc-item-btn" + (isActive ? " active" : "");
      if (isActive) btn.setAttribute("aria-current", "true");
      btn.innerHTML = `
        <span class="doc-item-title">${escapeHtml(doc.title)}</span>
        <span class="doc-item-meta">
          <span class="ver-tag">${doc.latestVersionNum ? `v${doc.latestVersionNum}` : "초안"}</span>
          <span>${fmtTime(doc.updatedAt)}</span>
        </span>
      `;
      btn.addEventListener("click", () => selectDocument(doc.id));
      li.appendChild(btn);
      list.appendChild(li);
    }
  }
  $("load-more-docs").classList.toggle("hidden", !state.docsHasNext);
}

let selectSeq = 0;

async function selectDocument(docId) {
  const seq = ++selectSeq;
  resetDeleteConfirm();
  const cached = state.docs.find((d) => d.id === docId) || null;
  const cachedVerId = cached ? cached.currentVersionId : null;

  const [docRes, versionsRes, cachedContentRes] = await Promise.all([
    api(`/documents/${docId}`),
    api(`/documents/${docId}/versions?size=20`),
    cachedVerId ? api(`/documents/${docId}/versions/${cachedVerId}`) : Promise.resolve(null),
  ]);
  if (seq !== selectSeq || !docRes.ok) return;

  state.selectedDoc = docRes.data;
  state.selectedVersion = null;
  $("empty-state").classList.add("hidden");
  $("editor-container").classList.remove("hidden");
  $("conflict-panel").classList.add("hidden");
  $("version-preview-box").classList.add("hidden");

  $("doc-title-input").value = docRes.data.title;
  $("doc-meta").textContent = `#${docRes.data.id} | ${fmtTime(docRes.data.updatedAt)}`;
  setStatus("");

  let content = "";
  if (docRes.data.currentVersionId) {
    if (cachedContentRes && docRes.data.currentVersionId === cachedVerId) {
      content = cachedContentRes.ok ? cachedContentRes.data.content : "";
    } else {
      const contentRes = await api(`/documents/${docId}/versions/${docRes.data.currentVersionId}`);
      if (seq !== selectSeq) return;
      content = contentRes.ok ? contentRes.data.content : "";
    }
  }
  state.savedContent = content;
  $("editor-textarea").value = content;
  updateDirtyState();

  if (state.previewMode) {
    $("editor-preview").innerHTML = renderMarkdown(content);
  }
  renderDocList();

  if (versionsRes.ok) {
    state.versions = versionsRes.data.items;
    state.versionsNextCursor = versionsRes.data.nextCursor;
    state.versionsHasNext = versionsRes.data.hasNext;
    renderVersionList();
  }
}

async function loadVersions(reset = true) {
  if (!state.selectedDoc) return;
  const params = new URLSearchParams({ size: "20" });
  if (!reset && state.versionsNextCursor) params.set("cursor", state.versionsNextCursor);

  const res = await api(`/documents/${state.selectedDoc.id}/versions?${params.toString()}`);
  if (!res.ok) return;

  state.versions = reset ? res.data.items : state.versions.concat(res.data.items);
  state.versionsNextCursor = res.data.nextCursor;
  state.versionsHasNext = res.data.hasNext;
  renderVersionList();
}

function renderVersionList() {
  const list = $("version-list");
  list.innerHTML = "";
  $("version-count").textContent = state.versionsHasNext
    ? `${state.versions.length}+`
    : String(state.versions.length);

  if (state.versions.length === 0) {
    const li = document.createElement("li");
    li.className = "list-empty";
    li.textContent = "저장된 버전이 없습니다.";
    list.appendChild(li);
  } else {
    for (const v of state.versions) {
      const li = document.createElement("li");
      const btn = document.createElement("button");
      const isActive = Boolean(state.selectedVersion && state.selectedVersion.id === v.id);
      btn.type = "button";
      btn.className = "version-item-btn" + (isActive ? " active" : "");
      if (isActive) btn.setAttribute("aria-current", "true");
      btn.innerHTML = `<strong>v${v.num}</strong><span>${fmtTime(v.createdAt)}</span>`;
      btn.addEventListener("click", () => previewVersion(v));
      li.appendChild(btn);
      list.appendChild(li);
    }
  }
  $("load-more-versions").classList.toggle("hidden", !state.versionsHasNext);
}

async function previewVersion(ver) {
  state.selectedVersion = ver;
  renderVersionList();
  const res = await api(`/documents/${state.selectedDoc.id}/versions/${ver.id}`);
  if (!res.ok) return;
  $("version-preview-title").textContent = `v${ver.num} (${fmtTime(ver.createdAt)})`;
  $("version-preview-content").textContent = res.data.content;
  $("version-preview-box").classList.remove("hidden");
}

async function saveCurrentDocument(contentOverride = null, baseOverride = undefined) {
  if (!state.selectedDoc) return;
  const docId = state.selectedDoc.id;
  const content = contentOverride !== null ? contentOverride : $("editor-textarea").value;
  const baseVersionId = baseOverride !== undefined ? baseOverride : state.selectedDoc.currentVersionId;

  const res = await api(`/documents/${docId}/versions`, {
    method: "POST",
    headers: { "Idempotency-Key": genUuid() },
    body: JSON.stringify({ baseVersionId, content }),
  });

  if (res.status === 201) {
    state.selectedDoc.currentVersionId = res.data.id;
    state.selectedDoc.updatedAt = res.data.createdAt;
    state.savedContent = content;
    updateDirtyState();
    $("doc-meta").textContent = `#${docId} | ${fmtTime(res.data.createdAt)}`;
    setStatus(`v${res.data.num} 저장됨`);
    await Promise.all([loadDocuments(true), loadVersions(true)]);
    return res;
  }

  if (res.status === 409) {
    await showConflictComparison(docId, res.data);
    await loadDocuments(true);
    return res;
  }

  setStatus(res.data?.message || `저장 실패 (${res.status})`, true);
  return res;
}

async function showConflictComparison(docId, conflict) {
  state.lastConflictCopyId = conflict.conflictCopyId;
  const [serverRes, copyRes] = await Promise.all([
    conflict.currentVersionId
      ? api(`/documents/${docId}/versions/${conflict.currentVersionId}`)
      : Promise.resolve({ ok: true, data: { content: "" } }),
    api(`/documents/${conflict.conflictCopyId}/versions/${conflict.conflictCopyVersionId}`),
  ]);

  $("diff-server").textContent = serverRes.ok ? serverRes.data.content : "(불러오기 실패)";
  $("diff-copy-label").textContent = `내 수정 (${conflict.conflictCopyTitle})`;
  $("diff-copy").textContent = copyRes.ok ? copyRes.data.content : "(불러오기 실패)";
  $("conflict-panel").classList.remove("hidden");

  // 원본 에디터를 최신 서버 버전으로 동기화
  state.selectedDoc.currentVersionId = conflict.currentVersionId;
  if (serverRes.ok) {
    state.savedContent = serverRes.data.content;
    $("editor-textarea").value = serverRes.data.content;
    updateDirtyState();
    if (state.previewMode) {
      $("editor-preview").innerHTML = renderMarkdown(serverRes.data.content);
    }
  }
  setStatus("409 충돌 감지: 사본 생성 완료", true);
  await loadVersions(true);
}

async function createNewDocument(triggerBtn) {
  await withBusy(triggerBtn, "생성 중...", async () => {
    const res = await api("/documents", {
      method: "POST",
      body: JSON.stringify({ title: "" }),
    });
    if (res.ok) {
      await loadDocuments(true);
      await selectDocument(res.data.id);
      setStatus("새 노트를 만들었습니다.");
      const titleInput = $("doc-title-input");
      titleInput.focus();
      titleInput.select();
    } else {
      setStatus(res.data?.message || "노트 생성에 실패했습니다.", true);
    }
  });
}

async function renameCurrentDocument() {
  if (!state.selectedDoc) return;
  const title = $("doc-title-input").value.trim();
  if (!title) {
    setStatus("제목은 비어 있을 수 없습니다.", true);
    $("doc-title-input").focus();
    return;
  }
  await withBusy($("rename-btn"), "저장 중...", async () => {
    const res = await api(`/documents/${state.selectedDoc.id}`, {
      method: "PATCH",
      body: JSON.stringify({ title }),
    });
    if (res.ok) {
      state.selectedDoc.title = res.data.title;
      state.selectedDoc.updatedAt = res.data.updatedAt;
      $("doc-meta").textContent = `#${res.data.id} | ${fmtTime(res.data.updatedAt)}`;
      setStatus("제목을 저장했습니다.");
      await loadDocuments(true);
    } else {
      setStatus(res.data?.message || "제목 변경 실패", true);
    }
  });
}

// ===== 이벤트 바인딩 =====

$("demo-btn").addEventListener("click", async () => {
  await withBusy($("demo-btn"), "체험 계정 생성 중...", async () => {
    const res = await api("/auth/demo", { method: "POST" });
    if (res.ok) {
      await enterApp(res.data.accessToken);
    } else {
      showAuth(res.data?.message || "데모 로그인에 실패했습니다.");
    }
  });
});

function setAuthMode(mode) {
  state.authMode = mode;
  const isSignup = mode === "signup";
  $("tab-login").classList.toggle("active", !isSignup);
  $("tab-login").setAttribute("aria-selected", String(!isSignup));
  $("tab-signup").classList.toggle("active", isSignup);
  $("tab-signup").setAttribute("aria-selected", String(isSignup));
  $("name-field").classList.toggle("hidden", !isSignup);
  $("auth-name").required = isSignup;
  $("auth-password").autocomplete = isSignup ? "new-password" : "current-password";
  $("auth-submit").textContent = isSignup ? "회원가입 후 로그인" : "로그인";
  $("auth-error").classList.add("hidden");
}

$("tab-login").addEventListener("click", () => setAuthMode("login"));
$("tab-signup").addEventListener("click", () => setAuthMode("signup"));

$("auth-form").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("auth-error").classList.add("hidden");
  const email = $("auth-email").value.trim();
  const password = $("auth-password").value;

  if (state.authMode === "signup") {
    const name = $("auth-name").value.trim();
    if (!name) {
      showAuth("이름을 입력해 주세요.");
      $("auth-name").focus();
      return;
    }
  }
  if (!email || !email.includes("@")) {
    showAuth("올바른 이메일 주소를 입력해 주세요.");
    $("auth-email").focus();
    return;
  }
  if (password.length < 8) {
    showAuth("비밀번호는 8자 이상이어야 합니다.");
    $("auth-password").focus();
    return;
  }

  await withBusy($("auth-submit"), "처리 중...", async () => {
    if (state.authMode === "signup") {
      const name = $("auth-name").value.trim();
      const signupRes = await api("/auth/signup", {
        method: "POST",
        body: JSON.stringify({ name, email, password }),
      });
      if (!signupRes.ok) {
        showAuth(signupRes.data?.message || "회원가입에 실패했습니다.");
        return;
      }
    }

    const loginRes = await api("/auth/login", {
      method: "POST",
      body: JSON.stringify({ email, password }),
    });
    if (!loginRes.ok) {
      showAuth(loginRes.data?.message || "로그인에 실패했습니다.");
      return;
    }
    await enterApp(loginRes.data.accessToken);
  });
});

$("logout-btn").addEventListener("click", () => logout());

let searchTimer = null;
$("search-input").addEventListener("input", (e) => {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(() => {
    state.searchQuery = e.target.value.trim();
    loadDocuments(true);
  }, 200);
});

$("load-more-docs").addEventListener("click", () => loadDocuments(false));
$("load-more-versions").addEventListener("click", () => loadVersions(false));

$("new-doc-btn").addEventListener("click", () => createNewDocument($("new-doc-btn")));
$("empty-new-btn").addEventListener("click", () => createNewDocument($("empty-new-btn")));

$("rename-btn").addEventListener("click", renameCurrentDocument);
$("doc-title-input").addEventListener("keydown", (e) => {
  if (e.key === "Enter") {
    e.preventDefault();
    renameCurrentDocument();
  }
});

$("editor-textarea").addEventListener("input", updateDirtyState);

$("toggle-preview-btn").addEventListener("click", () => {
  state.previewMode = !state.previewMode;
  const btn = $("toggle-preview-btn");
  btn.textContent = state.previewMode ? "편집" : "미리보기";
  btn.setAttribute("aria-pressed", String(state.previewMode));
  $("editor-textarea").classList.toggle("hidden", state.previewMode);
  $("editor-preview").classList.toggle("hidden", !state.previewMode);
  if (state.previewMode) {
    $("editor-preview").innerHTML = renderMarkdown($("editor-textarea").value);
  }
});

$("save-btn").addEventListener("click", async () => {
  await withBusy($("save-btn"), "저장 중...", () => saveCurrentDocument());
});

$("delete-btn").addEventListener("click", async () => {
  if (!state.selectedDoc) return;
  const btn = $("delete-btn");
  if (!btn.classList.contains("confirming")) {
    btn.classList.add("confirming");
    btn.textContent = "삭제 확인";
    state.deleteConfirmTimer = setTimeout(resetDeleteConfirm, 3000);
    return;
  }

  resetDeleteConfirm();
  await withBusy(btn, "삭제 중...", async () => {
    const res = await api(`/documents/${state.selectedDoc.id}`, { method: "DELETE" });
    if (res.status === 204) {
      state.selectedDoc = null;
      state.savedContent = "";
      updateDirtyState();
      $("editor-container").classList.add("hidden");
      $("empty-state").classList.remove("hidden");
      $("version-list").innerHTML = "";
      $("version-count").textContent = "0";
      $("version-preview-box").classList.add("hidden");
      await loadDocuments(true);
      if (state.docs.length > 0) await selectDocument(state.docs[0].id);
    } else {
      setStatus(res.data?.message || "삭제에 실패했습니다.", true);
    }
  });
});

$("conflict-demo-btn").addEventListener("click", async () => {
  if (!state.selectedDoc) return;
  await withBusy($("conflict-demo-btn"), "시연 중...", async () => {
    const docId = state.selectedDoc.id;
    const staleBaseId = state.selectedDoc.currentVersionId;
    const baseText = $("editor-textarea").value || "";
    const myDraft = baseText + "\n\n[내 기기 A에서 수정한 내용]";
    const otherDeviceContent = baseText + "\n\n[다른 기기 B가 먼저 저장한 내용]";

    // 1) 다른 기기 B가 현재 기준으로 먼저 저장 (201)
    const first = await api(`/documents/${docId}/versions`, {
      method: "POST",
      headers: { "Idempotency-Key": genUuid() },
      body: JSON.stringify({ baseVersionId: staleBaseId, content: otherDeviceContent }),
    });
    if (!first.ok) {
      setStatus("시연 준비 중 오류가 발생했습니다.", true);
      return;
    }

    // 2) 내 기기 A가 낡은 staleBaseId로 저장 -> 서버가 409 + 충돌 사본 생성
    await saveCurrentDocument(myDraft, staleBaseId);
  });
});

$("close-conflict-btn").addEventListener("click", () => {
  $("conflict-panel").classList.add("hidden");
});

$("open-copy-btn").addEventListener("click", () => {
  if (state.lastConflictCopyId) selectDocument(state.lastConflictCopyId);
});

$("restore-version-btn").addEventListener("click", async () => {
  if (!state.selectedVersion || !state.selectedDoc) return;
  const verNum = state.selectedVersion.num;
  await withBusy($("restore-version-btn"), "복원 중...", async () => {
    const content = $("version-preview-content").textContent;
    $("editor-textarea").value = content;
    const res = await saveCurrentDocument(content);
    if (res && res.status === 201) {
      setStatus(`v${verNum} 내용으로 새 버전을 저장해 복원했습니다.`);
    }
  });
});

// 전역 키보드 단축키 (Ctrl/Cmd+S 저장, Escape로 삭제 확인 취소)
document.addEventListener("keydown", (e) => {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "s") {
    if (state.selectedDoc && !$("app-view").classList.contains("hidden")) {
      e.preventDefault();
      withBusy($("save-btn"), "저장 중...", () => saveCurrentDocument());
    }
  } else if (e.key === "Escape") {
    resetDeleteConfirm();
  }
});

// 초기 진입
if (state.token) {
  enterApp(state.token);
} else {
  showAuth();
}
