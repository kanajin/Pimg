const $ = (selector) => document.querySelector(selector);
const invoke = (command, args) => window.__TAURI__.core.invoke(command, args);
let connections = [];
let selected = null;
let busy = false;
let draft = false;

function showError(error) {
  $("#error").textContent = String(error);
  $("#error").hidden = false;
}

function renderList() {
  $("#connections").replaceChildren();
  for (const connection of connections) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "connection";
    button.setAttribute("aria-current", String(connection.id === selected));
    const name = document.createElement("strong");
    name.textContent = connection.name;
    const address = document.createElement("span");
    address.textContent = connection.address;
    button.append(name, address);
    button.disabled = busy;
    button.addEventListener(
      "click",
      () =>
        void act(async () => {
          if (draft && !(await saveDraft())) return;
          select(connection.id);
        }),
    );
    $("#connections").append(button);
  }
  $("#empty").hidden = connections.length > 0;
}

function select(id) {
  selected = id;
  const connection = connections.find((item) => item.id === id);
  $("#name").value = connection?.name ?? "";
  $("#address").value = connection?.address ?? "";
  $("#form-title").textContent = connection ? "连接详情" : "添加连接";
  $("#open").hidden = !connection;
  $("#remove").hidden = !connection;
  draft = false;
  $("#cancel").hidden = true;
  renderList();
}

async function act(action) {
  if (busy) return;
  busy = true;
  $("#error").hidden = true;
  document
    .querySelectorAll("button")
    .forEach((button) => (button.disabled = true));
  $("#editor").setAttribute("aria-busy", "true");
  try {
    await action();
  } catch (error) {
    showError(error);
  } finally {
    busy = false;
    document
      .querySelectorAll("button")
      .forEach((button) => (button.disabled = false));
    $("#editor").removeAttribute("aria-busy");
  }
}

async function saveDraft() {
  if (!$("#editor").reportValidity()) return false;
  const name = $("#name").value;
  const address = $("#address").value;
  const oldIds = new Set(connections.map((item) => item.id));
  const saved = await invoke("save_connection", {
    id: selected,
    name,
    address,
  });
  connections = saved;
  selected ??= saved.find((item) => !oldIds.has(item.id))?.id ?? null;
  // Do not overwrite typing that happened while the native save was running.
  draft = $("#name").value !== name || $("#address").value !== address;
  $("#cancel").hidden = !draft;
  $("#open").hidden = selected === null;
  $("#remove").hidden = selected === null;
  $("#form-title").textContent = "连接详情";
  $("#status").textContent = "连接已保存";
  renderList();
  return !draft;
}

$("#editor").addEventListener("input", () => {
  draft = true;
  $("#cancel").hidden = false;
  $("#status").textContent = "";
});
$("#cancel").addEventListener("click", () => {
  select(selected);
  $("#error").hidden = true;
  $("#status").textContent = "未保存修改已放弃";
});
$("#editor").addEventListener("submit", (event) => {
  event.preventDefault();
  void act(saveDraft);
});
$("#add").addEventListener(
  "click",
  () =>
    void act(async () => {
      if (draft && !(await saveDraft())) return;
      select(null);
      $("#status").textContent = "";
      $("#name").focus();
    }),
);
$("#open").addEventListener(
  "click",
  () =>
    void act(async () => {
      if (draft && !(await saveDraft())) return;
      $("#status").textContent = "正在检查连接与证书…";
      try {
        await invoke("open_connection", { id: selected });
        $("#status").textContent = "素材窗口已打开。可在窗口内登录并管理素材。";
      } catch (error) {
        $("#status").textContent = "";
        throw error;
      }
    }),
);
$("#remove").addEventListener("click", () => $("#remove-dialog").showModal());
$("#remove-dialog").addEventListener("close", () => {
  if ($("#remove-dialog").returnValue !== "remove") return;
  void act(async () => {
    connections = await invoke("remove_connection", { id: selected });
    select(connections[0]?.id ?? null);
    $("#status").textContent = "连接已移除，NAS 素材未改变";
  });
});
window.addEventListener("beforeunload", (event) => {
  if (draft || busy) {
    event.preventDefault();
    event.returnValue = "";
  }
});
void act(async () => {
  if (!window.__TAURI__?.core)
    throw new Error("请从 Pimg 桌面客户端打开连接页");
  connections = await invoke("list_connections");
  select(connections[0]?.id ?? null);
});
