(() => {
  "use strict";
  const $ = selector => document.querySelector(selector);
  const all = selector => Array.from(document.querySelectorAll(selector));
  const app = $("#app"), pool = $("#mail-list-panel");
  let reader = $("#mail-reader-panel"), grip = $(".grip");
  const url = new URL(location.href);
  const key = "gator-mail.v04." + $("#mail-account-key").value + ".";
  function get(name, fallback = "") {
    try { return sessionStorage.getItem(key + name) ?? fallback; } catch { return fallback; }
  }
  function put(name, value) {
    try { sessionStorage.setItem(key + name, value); } catch { /* Las preferencias son opcionales. */ }
  }
  if (app.classList.contains("manage")) {
    document.body.classList.add("manage");
    const back = $(".v-return");
    const saved = new URL(get("return", back.href), location.href);
    if (saved.origin === location.origin && saved.pathname === location.pathname && !saved.searchParams.has("action"))
      back.href = saved.href;
  }
  const narrow = matchMedia("(max-width:1040px)");
  const small = matchMedia("(max-width:700px)");
  const folderIcons = {"fa-inbox":"inbox","fa-paper-plane":"send","fa-file-alt":"file","fa-shield-alt":"shield","fa-trash-alt":"trash"};
  all(".v-folders > div > details").forEach((group, i) => {
    group.classList.add(i ? "v-personal" : "v-system");
    group.open = true;
    if (i) {
      group.querySelector("summary span:last-child").textContent = $("#v-profile .vi-folder + span").textContent;
      group.querySelector("summary span").className = "v-icon vi-down";
    }
  });
  all(".mail-folder[data-folder] .mail-folder-icon").forEach(icon => {
    const type = Array.from(icon.classList).find(k => folderIcons[k]);
    icon.className = "v-icon vi-" + (folderIcons[type] || "folder");
  });
  const folders = all(".v-side a[data-folder]");
  const inbox = folders.find(a => a.dataset.folder.toUpperCase() === "INBOX");
  const spam = folders.find(a => a.querySelector(".vi-shield"));
  if (spam) spam.querySelector("strong span:last-child").textContent = document.body.dataset.spam;
  if (inbox) {
    const starred = inbox.cloneNode(true);
    const target = new URL(inbox.href);
    target.searchParams.set("star","1");
    starred.href = target.href;
    starred.removeAttribute("data-folder");
    starred.removeAttribute("data-csrf");
    starred.querySelector("small")?.remove();
    starred.querySelector(".v-icon").className = "v-icon vi-star";
    starred.querySelector("strong span:last-child").textContent = document.body.dataset.starred;
    const active = pool?.dataset.folder.toUpperCase() === "INBOX" && url.searchParams.get("star") === "1";
    starred.classList.toggle("active", !!active);
    if (active) inbox.classList.remove("active");
    inbox.after(starred);
    const archive = folders.find(a => a.dataset.folder === pool?.dataset.archive);
    if (archive) {
      archive.querySelector(".v-icon").className = "v-icon vi-archive";
      archive.querySelector("strong span:last-child").textContent = document.body.dataset.archived;
      if (spam) spam.before(archive);
    }
  }
  const folderMenu = $("#mail-folder-menu");
  const shade = () => app.classList.remove("drawer");
  document.addEventListener("keydown", event => {
    if (event.key === "Escape") shade();
  });
  document.addEventListener("click", event => {
    const button = event.target.closest("[data-do]");
    if (button?.dataset.do === "collapse" || button?.dataset.do === "folders") {
      if (narrow.matches) app.classList.toggle("drawer");
      else app.classList.toggle("collapsed");
      return;
    }
    if (!event.target.closest(".v-side")) shade();
    if (button?.dataset.do === "close") button.closest("dialog").close();
    if (button?.dataset.do === "newFolder") {
      const child = $("#mail-folder-child");
      child.dataset.folder = "";
      child.dataset.csrf = folderMenu.dataset.csrf;
      child.click();
    }
  });
  function desk() {
    const table = $("#v-users, #v-rules");
    const dialog = $("#v-record");
    const create = $('[data-do="createRecord"]');
    const txt = document.body.dataset;
    if (!dialog) return;
    const source = document.getElementById(create.dataset.target);
    create.hidden = !source;
    function edit(form, label) {
      const old = form.parentElement, hidden = form.hidden;
      dialog.querySelector("h2").textContent = label;
      form.hidden = false;
      dialog.querySelector(".v-form").append(form);
      const cancel = dialog.querySelector(".v-cancel");
      const save = form.querySelector(".btn-primary");
      if (save) save.after(cancel);
      dialog.onclose = () => {
        dialog.append(cancel);
        form.hidden = hidden;
        old.append(form);
        form.reset();
        form.elements.field?.dispatchEvent(new Event("change"));
      };
      dialog.showModal();
    }
    if (source) create.onclick = () => edit(source,create.title);
    if ($("#mail-new-filter")?.open) create.click();
    if (!table) return;
    const directory = table.id === "v-users";
    const records = all(directory ? ".mail-record .mail-admin-user" : ".mail-record .mail-filter-rule-form");
    const body = table.querySelector("tbody");
    const cell = (row, value, cls) => {
      const td = row.insertCell();
      if (cls) td.className = cls;
      td.textContent = value;
      return td;
    };
    const icon = key => {
      const node = document.createElement("span");
      node.className = "v-icon vi-" + key;
      return node;
    };
    records.forEach((record,index) => {
      record.parentElement.hidden = true;
      const row = body.insertRow();
      const f = record.elements;
      const enabled = directory ? f.enabled.value === "true" : f.enabled.checked;
      const label = enabled ? (directory ? txt.allowed : txt.active) : (directory ? txt.denied : txt.paused);
      if (directory) {
        const who = cell(row,f.name.value,"userName");
        const avatar = document.createElement("span");
        avatar.className = "avatar";
        avatar.textContent = f.name.value.split(/\s+/).slice(0,2).map(s => s.charAt(0)).join("").toUpperCase();
        who.prepend(avatar);
        cell(row,f.user.value);
        cell(row,f.email.value);
        cell(row,f.sessionTimeoutMinutes.value + " min");
      } else {
        const chosen = select => select.selectedOptions[0]?.textContent || "";
        cell(row,f.priority.value);
        cell(row,f.name.value,"ruleName");
        cell(row,chosen(f.field)+" "+chosen(f.operator)+" “"+f.value.value+"”");
        cell(row,chosen(f.destination)).prepend(icon("folder"));
      }
      const state = document.createElement("span");
      state.className = "state" + (enabled ? "" : " off");
      state.textContent = label;
      cell(row,"").append(state);
      const actions = cell(row,"");
      const action = (title, key, handle) => {
        const button = document.createElement("button");
        button.type = "button";
        button.className = key === "trash" ? "icon danger" : "icon";
        button.title = title;
        button.setAttribute("aria-label", title + " " + f.name.value);
        button.append(icon(key));
        button.onclick = handle;
        actions.append(button);
      };
      action(txt.edit,"edit",()=>edit(record,txt.edit+" · "+f.name.value));
      const remove = record.querySelector(".mail-filter-delete");
      if (remove) action(txt.delete,"trash",()=>remove.click());
    });
    if (!directory) return;
    let page = 0;
    const input = $("#v-find");
    function render() {
      const query = input.value.trim().toLowerCase();
      const matches = [...body.rows].filter(row => row.textContent.toLowerCase().includes(query));
      const start = page * 10;
      const visible = new Set(matches.slice(start,start+10));
      for (const row of body.rows) row.hidden = !visible.has(row);
      $(".v-range").textContent = (matches.length ? start+1 : 0)+"–"+(start+visible.size)+" de "+matches.length;
      $(".v-desk .pager strong").textContent = page+1;
      $('[data-do="vprev"]').disabled = !page;
      $('[data-do="vnext"]').disabled = start+10 >= matches.length;
    }
    input.oninput = $('[data-do="find"]').onclick = () => { page=0; render(); };
    $('[data-do="vprev"]').onclick = () => { page--; render(); };
    $('[data-do="vnext"]').onclick = () => { page++; render(); };
    render();
  }
  if (app.classList.contains("manage")) desk();

  $("#mail-signature-file")?.addEventListener("change", event => {
    const input = event.target, file = input.files[0];
    input.form.querySelector("img")?.remove();
    if (!file || !["image/png","image/jpeg"].includes(file.type) || file.size > 2097152) return;
    const preview = new Image(), local = new FileReader();
    preview.alt = file.name;
    preview.className = "mail-signature-preview";
    local.onload = () => preview.src = local.result;
    input.form.prepend(preview);
    local.readAsDataURL(file);
  });
  if (!pool) return;
  let unreadControl;
  function showUnread() {
    const button = reader.querySelector('[data-do="unseen"]');
    unreadControl = button.cloneNode(true);
    button.dataset.do = "seen";
    button.title = document.body.dataset.mark;
    button.setAttribute("aria-label",button.title);
    button.querySelector(".v-icon").className = "v-icon vi-open";
  }

  if (reader && pool.dataset.unread === "true") showUnread();
  if (url.searchParams.get("action") === "refresh") {
    url.searchParams.delete("action");
    url.searchParams.delete("nav");
    history.replaceState(history.state, "", url);
  }
  const savedUrl = new URL(url);
  savedUrl.searchParams.delete("action");
  put("return", savedUrl.pathname + savedUrl.search);
  const rows = all("tr[data-id]");
  const form = $("#v-search"), filters = $("#v-filter");
  const columns = $("#v-columns"), scroller = $(".scroller");
  let mode = get("mode", "c"), targets = [];
  let full = !!reader && (url.searchParams.get("reader") === "full" || (mode === "a" && url.searchParams.has("uid")));
  function cut(n) {
    const val = Math.round(Math.max(mode === "b" ? 35 : 37, Math.min(mode === "b" ? 68 : 74, n)));
    app.querySelector(".stack").style.setProperty("--cut", val + "%");
    grip?.setAttribute("aria-valuenow", val);
    put("cut." + mode, val);
  }
  function layout() {
    app.classList.remove("a","b","c","full");
    app.classList.add(mode);
    app.classList.toggle("full", full || !!reader && mode === "b" && small.matches && url.searchParams.has("uid"));
    if (mode === "b" && small.matches && !url.searchParams.has("uid")) app.classList.add("a");
    all("[data-mode]").forEach(button => {
      button.classList.toggle("active", button.dataset.mode === mode);
      button.setAttribute("aria-pressed", String(button.dataset.mode === mode));
    });
    grip?.setAttribute("aria-orientation", mode === "c" ? "horizontal" : "vertical");
    cut(+get("cut." + mode, mode === "b" ? 58.55 : 58));
    put("mode", mode);
  }
  layout();
  small.addEventListener("change", () => { layout(); firstPreview(); });
  function enableResize() {
    grip?.addEventListener("pointerdown", event => {
      const bounds = grip.parentElement.getBoundingClientRect();
      grip.setPointerCapture(event.pointerId);
      grip.onpointermove = e => cut(100 * (mode === "b" ? (e.clientX - bounds.left) / bounds.width : (e.clientY - bounds.top) / bounds.height));
      grip.onlostpointercapture = () => grip.onpointermove = null;
    });
    grip?.addEventListener("keydown", e => {
      if (!e.key.startsWith("Arrow")) return;
      e.preventDefault();
      cut(+grip.getAttribute("aria-valuenow") + (["ArrowLeft","ArrowUp"].includes(e.key) ? -2 : 2));
    });
  }
  enableResize();
  function applyColumns() {
    columns.querySelectorAll("input").forEach(input => {
      pool.classList.toggle(input.name === "bytes" ? "with-bytes" : "no-" + input.name,
        input.name === "bytes" ? input.checked : !input.checked);
      put("column." + input.name, Number(input.checked));
    });
  }
  function readColumns() {
    columns.querySelectorAll("input").forEach(input => {
      input.checked = get("column." + input.name, input.name === "bytes" ? "0" : "1") === "1";
    });
  }
  readColumns();
  applyColumns();
  const fields = [...filters.querySelectorAll("input,select")];
  function restoreFilters() {
    fields.forEach(field => {
      const value = url.searchParams.get(field.name) || "";
      if (field.type === "checkbox") field.checked = value === "1";
      else field.value = value;
    });
  }
  restoreFilters();
  const count = fields.filter(f => url.searchParams.get(f.name)).length;
  if (count) {
    const button = $('[data-do="filter"]');
    button.classList.add("chosen");
    button.querySelector("span").append(" · " + count);
  }
  function withFilters(href) {
    const target = new URL(href, location.href);
    fields.forEach(f => {
      const value = url.searchParams.get(f.name);
      if (value) target.searchParams.set(f.name, value);
    });
    if (mode === "a") target.searchParams.set("preview","a");
    return target.href;
  }
  all(".v-open,.pager a").forEach(a => a.href = withFilters(a.href));
  $("#limit").onchange = e => location.assign(withFilters(e.target.value));
  form.addEventListener("submit", e => {
    e.preventDefault();
    const data = new URLSearchParams(new FormData(form));
    if (data.get("since") && data.get("until") && data.get("since") > data.get("until")) {
      form.elements.until.min = data.get("since");
      form.elements.until.reportValidity();
      return;
    }
    for (const [k,v] of [...data]) if (!v) data.delete(k);
    if (mode === "a") data.set("preview","a");
    if (e.submitter?.dataset.do === "show") data.set("action", "refresh");
    location.assign(form.action + "?" + data);
  });
  form.addEventListener("keydown", e => {
    if (e.key === "Enter" && e.target.matches("input") && !e.isComposing) {
      e.preventDefault();
      form.requestSubmit();
    }
  });
  filters.addEventListener("input", () => form.elements.until.removeAttribute("min"));
  filters.addEventListener("close", restoreFilters);
  const selected = () => all(".mail-message-select:checked").map(input => input.value);
  function selection() {
    const n = selected().length;
    form.hidden = n > 0;
    $(".bulk").hidden = n === 0;
    $("#selectionCount").textContent = n;
  }
  pool.addEventListener("change", selection);
  if (scroller) scroller.scrollTop = Number(history.state?.scroll || 0);
  let pending;
  function markRowRead(row) {
    if (!row.classList.replace("is-unread","is-read")) return;
    const badge = folders.find(a => a.dataset.folder === pool.dataset.folder)?.querySelector("small");
    if (badge) {
      badge.textContent = Math.max(0, Number(badge.textContent)-1);
      if (badge.textContent === "0") badge.remove();
    }
    if (pool.dataset.folder === "INBOX") {
      const unread = $('[data-stat="unread"] strong'), read = $('.stats a:nth-child(3) strong');
      if (unread) unread.textContent = Math.max(0, Number(unread.textContent)-1);
      if (read) read.textContent = Number(read.textContent)+1;
    }
  }
  async function openRow(row, automatic, expand = false) {
    const uid = row.dataset.id;
    const target = new URL(row.querySelector(".v-open").href);
    if (target.searchParams.has("action")) {
      if (!automatic) location.assign(target);
      return;
    }
    if (pending?.uid === uid && pending.automatic === automatic) {
      pending.expand ||= expand;
      return;
    }
    pending?.controller.abort();
    const task = {uid, automatic, expand, controller:new AbortController()};
    pending = task;
    const unread = row.classList.contains("is-unread");
    row.setAttribute("aria-busy","true");
    try {
      if (reader?.dataset.uid === uid) {
        if (!automatic && unread) {
          await post("messageFlag",{uid,flag:"seen",value:1});
          if (pending !== task) return;
          const button = reader.querySelector('[data-do="seen"]');
          if (button && unreadControl) button.replaceWith(unreadControl);
        }
      } else {
        const endpoint = new URL(form.action);
        endpoint.search = new URLSearchParams({action:"readerPanel",folder:pool.dataset.folder,uid});
        if (automatic) endpoint.searchParams.set("peek","1");
        const response = await fetch(endpoint,{signal:task.controller.signal,redirect:"error"});
        if (!response.ok) throw new Error(String(response.status));
        const template = document.createElement("template");
        template.innerHTML = await response.text();
        if (pending !== task || (automatic && app.classList.contains("a"))) return;
        const fragment = template.content, panel = fragment.querySelector("#mail-reader-panel");
        if (panel?.dataset.uid !== uid || fragment.querySelector("#mail-account-key")?.value !== $("#mail-account-key").value
            || panel.querySelector('[name="folder"]')?.value !== pool.dataset.folder) throw new Error("Invalid reader");
        if (!grip) {
          grip = fragment.querySelector(".grip");
          $(".v-blank").replaceWith(grip);
          enableResize();
        }
        if (reader) reader.replaceWith(panel);
        else grip.after(panel);
        reader = panel;
        if (automatic && unread) showUnread();
        const star = row.querySelector(".star");
        if (star?.dataset.known) setStar(uid,star.classList.contains("on"));
        fileTypes();
      }
      if (!automatic) {
        markRowRead(row);
        target.searchParams.set("preview",mode);
        put("scroll", scroller.scrollTop);
        url.href = target.href;
        history.replaceState(history.state,"",url);
        put("return",url.pathname + url.search);
      }
      $(".is-selected")?.classList.remove("is-selected");
      row.classList.add("is-selected");
      full = task.expand || mode === "a";
      if (task.expand) reader.scrollTop = 0;
      layout();
    } catch (error) {
      if (pending !== task || automatic) return;
      if (task.expand) target.searchParams.set("reader","full");
      location.assign(target);
    } finally {
      if (pending === task) pending = null;
      if (pending?.uid !== uid) row.removeAttribute("aria-busy");
    }
  }
  function firstPreview() {
    if (!reader && !pending && rows.length && !app.classList.contains("a") && !url.searchParams.has("uid"))
      openRow(rows[0],true);
  }
  firstPreview();
  rows.forEach(row => {
    const a = row.querySelector(".v-open");
    row.addEventListener("click", e => {
      if (e.target.closest("input,button") || e.ctrlKey || e.metaKey || e.shiftKey || e.altKey) return;
      e.preventDefault();
      openRow(row,false,e.detail === 2);
    });
    row.addEventListener("keydown", e => {
      if (e.target !== a || !["ArrowUp","ArrowDown"].includes(e.key)) return;
      e.preventDefault();
      (e.key === "ArrowUp" ? row.previousElementSibling : row.nextElementSibling)?.querySelector(".v-open").focus();
    });
  });
  if (scroller && url.searchParams.has("uid")) scroller.scrollTop = +get("scroll");
  $(".is-selected")?.scrollIntoView({block:"nearest"});
  function fileTypes() {
    all(".filetype").forEach(el => {
      const ext = el.parentElement.querySelector("strong").textContent.split(".").pop().slice(0,4);
      el.textContent = ext.toUpperCase();
      el.classList.toggle("csv", ext.toLowerCase() === "csv");
    });
  }
  fileTypes();
  function post(action, values) {
    const data = new URLSearchParams({action,csrf:pool.dataset.csrf,folder:pool.dataset.folder});
    for (const [k,v] of Object.entries(values)) for (const item of [].concat(v)) data.append(k,item);
    return fetch(form.action,{method:"POST",body:data,headers:{Accept:"application/json"}}).then(async response => {
      if (!response.ok || response.redirected) throw new Error(String(response.status));
      return response.json();
    });
  }
  function setStar(uid, active) {
    all('[data-do="star"]').filter(b => b.dataset.uid === uid).forEach(b => {
      b.dataset.known = "1";
      b.classList.toggle("on", active);
      b.setAttribute("aria-pressed", String(active));
      b.disabled = false;
    });
  }
  if (rows.length && pool.dataset.loadDetails === "true") {
    all('[data-do="star"]').forEach(b => b.disabled = true);
    post("poolDetails", {uid:rows.map(row => row.dataset.id)}).then(details => {
      for (const row of rows) {
        const info = details[row.dataset.id];
        if (!info) continue;
        setStar(row.dataset.id, info.starred);
        row.classList.toggle("has-file",info.files);
        row.querySelector(".bytes").textContent = Math.ceil(info.bytes / 1024) + " KB";
        row.querySelector(".excerpt").textContent = info.excerpt;
      }
    }).catch(() => {
      all('[data-do="star"]').forEach(b => b.title = document.body.dataset.error);
    }).finally(() => {
      all('[data-do="star"]').forEach(b => b.disabled = false);
    });
  }
  function move(target, archive = 0) {
    const transfer = document.createElement("form");
    transfer.action = form.action;
    transfer.method = "post";
    for (const [key,value] of Object.entries({csrf:pool.dataset.csrf,action:"messageMove",source:pool.dataset.folder,archive,target,uid:targets})) {
      for (const item of [].concat(value)) {
        const input = document.createElement("input");
        input.type = "hidden";input.name = key;input.value = item;transfer.append(input);
      }
    }
    document.body.append(transfer);
    transfer.submit();
  }
  document.addEventListener("click", async event => {
    const b = event.target.closest("[data-do],[data-sort]");
    if (!b) return;
    const op = b.dataset.do;
    if (b.dataset.sort) {
      const key = b.dataset.sort;
      const direction = b.getAttribute("aria-pressed") === "true" ? -1 : 1;
      b.setAttribute("aria-pressed",String(direction === 1));
      const value = row => key === "who" ? row.querySelector(".text").textContent :
        key === "files" ? String(row.classList.contains("has-file")) :
        key === "when" ? row.dataset.epoch : row.querySelector("." + key).textContent;
      rows.sort((a,b) => direction * value(a).localeCompare(value(b),"es",{numeric:true}));
      rows[0]?.parentElement.append(...rows);
    }
    if (op === "mode") {
      mode = b.dataset.mode;
      full = false;
      layout();
      firstPreview();
    }
    if (op === "expand" || op === "back") {
      if (op === "back" && mode === "b" && small.matches) return location.assign(withFilters($(".v-open").href.split("&uid=")[0]));
      full = op === "expand";layout();
    }
    if (op === "filter") {restoreFilters();filters.showModal();}
    if (op === "columns") {readColumns();columns.showModal();}
    if (op === "columnsApply") {applyColumns();columns.close();}
    if (op === "apply") form.requestSubmit();
    if (op === "clear") {form.reset();fields.forEach(f => f.type === "checkbox" ? f.checked = false : f.value = "");form.requestSubmit();}
    if (op === "days") {
      const date = n => {
        const d = new Date();d.setDate(d.getDate()-n);d.setMinutes(d.getMinutes()-d.getTimezoneOffset());
        return d.toISOString().slice(0,10);
      };
      form.elements.since.value = date(+b.dataset.days);form.elements.until.value = date(0);
    }
    if (op === "headers") {$("#v-more").hidePopover();$("#v-headers").showModal();}
    if (op === "deselect") {$("#mail-select-all").checked=true;$("#mail-select-all").click();}
    const ids = b.closest(".bulk") ? selected() : [b.dataset.uid || reader?.dataset.uid];
    if (op === "move" || op === "archive") {
      targets = ids;
      if (op === "archive" && pool.dataset.archive !== pool.dataset.folder) return move(pool.dataset.archive || "Archive", 1);
      const choices = $(".moveChoices");
      choices.replaceChildren();
      folders.filter(folder => folder.dataset.folder !== pool.dataset.folder).forEach(folder => {
        const button = document.createElement("button");
        button.className = "folder";button.textContent = folder.dataset.folder;
        button.onclick = () => move(folder.dataset.folder);
        choices.append(button);
      });
      $("#v-move").showModal();
    }
    if (["star","seen","unseen"].includes(op)) {
      b.disabled = true;
      const star = op === "star";
      try {
        let value = op === "seen";
        if (star) value = b.dataset.known ? !b.classList.contains("on")
            : !(await post("poolDetails",{uid:ids}))[ids[0]].starred;
        await post("messageFlag",{uid:ids,flag:star?"star":"seen",value:Number(value)});
        if (star) {
          setStar(ids[0],value);
          if (!value && url.searchParams.get("star") === "1") {
            url.searchParams.delete("uid");
            location.assign(url.href);
          }
        } else {
          url.searchParams.delete("uid");url.searchParams.delete("action");
          location.assign(url.href);
        }
      } catch {
        b.disabled = false;
        Swal.fire({icon:"error",text:document.body.dataset.error});
      }
    }
  });
})();
