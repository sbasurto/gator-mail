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
  function mountPool(table) {
    const name = table.dataset.mailPool;
    const heads = [...table.tHead.rows[0].cells];
    const keys = heads.map(head => head.dataset.field || head.className);
    const form = $(".mail-filter-search");
    const settings = form?.elements;
    const order = settings && ((field,descending) => {
      settings.listSort.value = field;
      settings.listDir.value = descending ? "desc" : "asc";
      form.requestSubmit();
    });
    const controller = getPool({
      screen:"mail."+name, table, order,
      provider: () => ({
        columnas: Object.fromEntries(keys.map(k => [k,{}])),
        columnasOrden: keys,
        renglones: [...table.tBodies[0].rows]
      }),
      value: (row,key) => key === "who" ? row.querySelector(".text").textContent :
        key === "files" ? +row.classList.contains("has-file") :
        key === "when" ? row.dataset.epoch : row.querySelector("."+key).textContent
    });
    if (!settings) return controller;
    settings.listSize.onchange = () => form.requestSubmit();
    const menu = $("#pool-columns");
    const visible = new Set(keys);
    heads.forEach((head,i) => {
      const field = keys[i];
      if (settings.listSort.value === field)
        head.setAttribute("aria-sort", settings.listDir.value === "desc" ? "descending" : "ascending");
      if (!i || field === "actions") return;
      const label = document.createElement("label"), check = document.createElement("input");
      check.type = "checkbox";
      const pref = "pool."+name+"."+field;
      check.checked = get(pref,"1") === "1";
      if (!check.checked) visible.delete(field);
      check.onchange = () => {
        if (check.checked) visible.add(field); else visible.delete(field);
        put(pref,Number(check.checked));
        controller.display([...visible]);
      };
      label.append(check,head.textContent.trim());
      menu.append(label);
    });
    controller.display([...visible]);
    return controller;
  }
  function desk() {
    const table = $(".records table[data-mail-pool]");
    if (!table) return;
    const kind = table.dataset.mailPool;
    const dialog = $("#v-record");
    const create = $('[data-do="createRecord"]');
    const txt = document.body.dataset;
    const source = create && document.getElementById(create.dataset.target);
    if (create) create.hidden = !source;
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
    const directory = kind === "users";
    const records = all(".v-sources form:not(.mail-admin-new):not(.mail-folder-admin-new)");
    const body = table.tBodies[0];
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
    records.forEach(record => {
      const row = body.insertRow(), f = record.elements;
      const actions = document.createElement("td");
      const action = (title, key, handle) => {
        const button = document.createElement("button");
        button.type = "button";
        button.className = key === "trash" ? "icon danger" : "icon";
        button.title = title;
        button.setAttribute("aria-label", title + " " + (f.name?.value || ""));
        button.append(icon(key));
        button.onclick = handle;
        actions.append(button);
      };
      if (kind === "spam") {
        for (const node of record.querySelectorAll("small,strong,span")) cell(row,node.textContent);
        const button = record.querySelector(".mail-global-spam-delete");
        const unblock = button.cloneNode(true);
        unblock.type = "button";
        unblock.onclick = () => button.click();
        actions.append(unblock);
      } else {
        if (directory || kind === "contacts") {
          const who = cell(row,f.name.value,"userName");
          const avatar = document.createElement("span");
          avatar.className = "avatar";
          avatar.textContent = f.name.value.trim().split(/\s+/).slice(0,2).map(s => s.charAt(0)).join("").toUpperCase();
          who.prepend(avatar);
          if (directory) cell(row,f.user.value);
          cell(row,f.email.value);
          if (directory) cell(row,f.sessionTimeoutMinutes.value + " min");
          if (kind === "contacts") {
            if (f.owner) cell(row,f.owner.value);
            if (f.group) cell(row,f.group.value);
            if (f.email.value) action(txt.write,"mail",() => {
              const next = new URL(record.getAttribute("action"),location.href);
              next.search = new URLSearchParams({action:"compose",recipient:f.email.value});
              location.assign(next);
            });
          }
        } else if (kind === "folders") {
          cell(row,f.folder.value,"ruleName").prepend(icon("folder"));
          cell(row,record.querySelector(".mail-admin-status").textContent);
        } else {
          const chosen = select => select.selectedOptions[0]?.textContent || "";
          cell(row,f.priority.value);
          cell(row,f.name.value,"ruleName");
          cell(row,chosen(f.field)+" "+chosen(f.operator)+" “"+f.value.value+"”");
          cell(row,chosen(f.destination)).prepend(icon("folder"));
        }
        if (directory || kind === "rules") {
          const enabled = directory ? f.enabled.value === "true" : f.enabled.checked;
          const state = document.createElement("span");
          state.className = "state" + (enabled ? "" : " off");
          state.textContent = enabled ? (directory ? txt.allowed : txt.active) : (directory ? txt.denied : txt.paused);
          cell(row,"").append(state);
        }
        const modify = () => edit(record,txt.edit+" · "+f.name.value);
        action(txt.edit,"edit",modify);
        row.ondblclick = e => { if (!e.target.closest("button")) modify(); };
        const remove = record.querySelector(".mail-filter-delete");
        if (remove) action(txt.delete,"trash",()=>remove.click());
        const destroy = record.querySelector('[value="contactDelete"],[value="folderDelete"]');
        if (destroy) {
          const title = kind === "contacts" ? txt.deleteContact : txt.deleteFolder;
          const confirm = async () => {
            const answer = await Swal.fire({target:record.closest("dialog") || document.body, titleText:title,
              text:f.name.value,icon:"warning",showCancelButton:true,confirmButtonText:txt.confirmDelete,cancelButtonText:txt.cancel});
            if (answer.isConfirmed) record.requestSubmit(destroy);
          };
          destroy.onclick = e => { e.preventDefault(); confirm(); };
          action(title,"trash",confirm);
        }
      }
      row.append(actions);
    });
    mountPool(table);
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
  function rememberList() {
    const saved = new URL(url);
    for (const param of ["action","uid","reader"]) saved.searchParams.delete(param);
    put("return", saved.pathname + saved.search);
  }
  rememberList();
  const mailTable = pool.querySelector("table[data-mail-pool]");
  const mailPool = mailTable && mountPool(mailTable);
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
    if (mailPool) {
      const visible = [...mailTable.tHead.rows[0].cells].map(head => head.className);
      mailPool.display(visible.filter(k => !columns.querySelector('input[name="'+k+'"]:not(:checked)')));
    }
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
    // A visible preview can expand while IMAP acknowledges the read flag.
    if (expand && reader?.dataset.uid === uid) {
      full = true;
      reader.scrollTop = 0;
      layout();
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
        rememberList();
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
    if (op === "mode") {
      mode = b.dataset.mode;
      full = false;
      layout();
      firstPreview();
    }
    if (op === "expand" || op === "back") {
      if (pending) pending.expand = op === "expand";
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
