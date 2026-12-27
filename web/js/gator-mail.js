(() => {
    const mobileChallenge = document.getElementById("mail-mobile-challenge");
    if (mobileChallenge) {
        const status = mobileChallenge.querySelector(".mail-mobile-status");
        const cancellation = document.querySelector(".mail-mobile-cancel");
        let polling = true;
        let controller;
        if (cancellation) cancellation.addEventListener("submit", () => {
            polling = false;
            if (controller) controller.abort();
        });
        const schedule = delay => {
            if (polling && document.body.contains(mobileChallenge)) window.setTimeout(poll, delay);
        };
        const poll = async () => {
            try {
                controller = new AbortController();
                // A hidden input named "action" shadows HTMLFormElement.action in browsers.
                // Read the attribute explicitly so status polling always targets this page.
                const endpoint = mobileChallenge.getAttribute("action") || window.location.href;
                const response = await fetch(endpoint, {
                    method: "POST",
                    body: new FormData(mobileChallenge),
                    credentials: "same-origin",
                    headers: { Accept: "application/json" },
                    signal: controller.signal
                });
                if (response.redirected) {
                    polling = false;
                    window.location.replace(response.url);
                    return;
                }
                if (!response.ok) throw new Error(`HTTP ${response.status}`);
                const result = await response.json();
                if (result.status === "APPROVED" || result.status === "FALLBACK") {
                    polling = false;
                    window.location.replace(result.redirect || window.location.href);
                    return;
                }
                if (result.status === "REJECTED") {
                    polling = false;
                    if (result.redirect) window.location.replace(result.redirect);
                    else {
                        mobileChallenge.classList.add("is-rejected");
                        status.textContent = result.message || "El acceso fue rechazado.";
                    }
                    return;
                }
                status.textContent = "Esperando autorización en Gator Mobile…";
                schedule(2000);
            } catch (error) {
                if (!polling) return;
                status.textContent = "Reconectando para comprobar la autorización…";
                schedule(5000);
            } finally {
                controller = undefined;
            }
        };
        schedule(1000);
    }

    document.querySelectorAll(".mail-swal").forEach(alert => Swal.fire({
        icon: alert.classList.contains("mail-swal-success") ? "success" : "info",
        title: alert.title,
        text: alert.textContent
    }));

    document.querySelectorAll(".mail-password-reset").forEach(button => button.addEventListener("click", async event => {
        event.preventDefault();
        const result = await Swal.fire({
            target: button.closest("dialog") || document.body,
            title: "¿Restablecer contraseña?",
            text: "Se generará una contraseña temporal y el usuario deberá cambiarla al ingresar.",
            icon: "warning",
            showCancelButton: true,
            confirmButtonText: "Restablecer",
            cancelButtonText: "Cancelar"
        });
        if (result.isConfirmed) button.form.requestSubmit(button);
    }));

    document.querySelectorAll(".mail-user-delete").forEach(button => button.addEventListener("click", async event => {
        event.preventDefault();
        const destination = button.form.elements.destination;
        destination.required = true;
        const valid = button.form.reportValidity();
        destination.required = false;
        if (!valid) return;
        const user = button.form.elements.user.value;
        const result = await Swal.fire({
            target: button.closest("dialog") || document.body,
            title: `¿Retirar el buzón de ${user}?`,
            text: "Se bloqueará el acceso central y se trasladará el buzón a la cuenta de revisión. Se retirará la cuenta Linux; la identidad y su historial se conservan.",
            icon: "warning",
            showCancelButton: true,
            confirmButtonColor: "#b52f3a",
            confirmButtonText: "Bloquear y retirar buzón",
            cancelButtonText: "Cancelar"
        });
        if (result.isConfirmed) button.form.requestSubmit(button);
    }));

    document.querySelectorAll(".mail-filter-rule-form").forEach(form => {
        const field = form.elements.field;
        const operator = form.elements.operator;
        const header = form.elements.header;
        const headerLabel = form.querySelector(".mail-filter-header");
        const value = form.querySelector(".mail-filter-value");
        const update = () => {
            const size = field.value === "SIZE";
            const customHeader = field.value === "HEADER";
            const allowed = size ? ["GT", "LT"] : ["CONTAINS", "EQUALS", "STARTS_WITH", "ENDS_WITH"];
            [...operator.options].forEach(option => {
                option.hidden = option.disabled = !allowed.includes(option.value);
            });
            if (!allowed.includes(operator.value)) operator.value = allowed[0];
            headerLabel.hidden = !customHeader;
            header.required = customHeader;
            if (!customHeader) header.value = "";
            value.inputMode = size ? "numeric" : "text";
            if (size) value.setAttribute("pattern", "[0-9]{1,12}");
            else value.removeAttribute("pattern");
            value.placeholder = size ? "1048576" : "Texto, dirección o asunto";
        };
        field.addEventListener("change", update);
        update();
        form.addEventListener("submit", async event => {
            if (event.submitter?.value !== "filterSave" || !form.elements.applyExisting?.checked
                    || form.dataset.replayConfirmed) return;
            event.preventDefault();
            const result = await Swal.fire({
            target: form.closest("dialog") || document.body,
                title: "¿Revisar mensajes existentes?",
                text: "Se volverán a evaluar los mensajes que permanecen en Entrada y podrían moverse de carpeta.",
                icon: "question",
                showCancelButton: true,
                confirmButtonText: "Guardar y revisar",
                cancelButtonText: "Cancelar"
            });
            if (result.isConfirmed) {
                form.dataset.replayConfirmed = "true";
                form.requestSubmit(event.submitter);
            }
        });
    });

    document.querySelectorAll(".mail-filter-delete").forEach(button => button.addEventListener("click", async event => {
        event.preventDefault();
        const result = await Swal.fire({
            target: button.closest("dialog") || document.body,
            title: "¿Eliminar este filtro?",
            text: "Los mensajes que ya fueron movidos no cambiarán.",
            icon: "warning",
            showCancelButton: true,
            confirmButtonText: "Eliminar",
            cancelButtonText: "Cancelar",
            confirmButtonColor: "#b52f3a"
        });
        if (result.isConfirmed) button.form.requestSubmit(button);
    }));

    document.querySelectorAll(".mail-global-spam-delete").forEach(button => button.addEventListener("click", async event => {
        event.preventDefault();
        const result = await Swal.fire({
            title: "¿Desbloquear este remitente?",
            text: "Los mensajes futuros dejarán de enviarse a Spam globalmente. Los ya movidos permanecerán allí.",
            icon: "warning",
            showCancelButton: true,
            confirmButtonText: "Desbloquear",
            cancelButtonText: "Cancelar"
        });
        if (result.isConfirmed) button.form.requestSubmit(button);
    }));

    document.querySelector(".mail-filter-apply")?.addEventListener("click", async event => {
        event.preventDefault();
        const button = event.currentTarget;
        const result = await Swal.fire({
            title: "¿Aplicar filtros a Entrada?",
            text: "Se revisarán los mensajes existentes y podrían moverse según el orden de las reglas activas.",
            icon: "question",
            showCancelButton: true,
            confirmButtonText: "Aplicar filtros",
            cancelButtonText: "Cancelar"
        });
        if (result.isConfirmed) button.form.requestSubmit(button);
    });

    document.querySelectorAll(".mail-event-complete-form").forEach(form => form.addEventListener("submit", async event => {
        event.preventDefault();
        const result = await Swal.fire({
            title: "¿Concluir evento?",
            text: "El evento dejará de aparecer como pendiente.",
            icon: "question",
            showCancelButton: true,
            confirmButtonText: "Concluir",
            cancelButtonText: "Cancelar"
        });
        if (result.isConfirmed) form.submit();
    }));

    const eventRows = [...document.querySelectorAll("#mail-dashboard-events .mail-dashboard-event")];
    const eventPageSize = document.getElementById("mail-events-page-size");
    const eventPageStatus = document.getElementById("mail-events-page-status");
    const eventPrevious = document.getElementById("mail-events-prev");
    const eventNext = document.getElementById("mail-events-next");
    if (eventPageSize && eventPageStatus && eventPrevious && eventNext) {
        let page = 0;
        const renderEvents = () => {
            const size = Number(eventPageSize.value) || 5;
            const pages = Math.max(1, Math.ceil(eventRows.length / size));
            page = Math.max(0, Math.min(page, pages - 1));
            eventRows.forEach((row, index) => row.hidden = index < page * size || index >= (page + 1) * size);
            eventPageStatus.textContent = `${eventRows.length} eventos · ${page + 1} / ${pages}`;
            eventPrevious.disabled = page === 0;
            eventNext.disabled = page >= pages - 1;
        };
        eventPageSize.addEventListener("change", () => { page = 0; renderEvents(); });
        eventPrevious.addEventListener("click", () => { page--; renderEvents(); });
        eventNext.addEventListener("click", () => { page++; renderEvents(); });
        renderEvents();
    }

    const post = (action, values, csrf) => {
        const form = document.createElement("form");
        form.method = "post";
        form.action = "mail";
        Object.entries({ action, csrf, ...values }).forEach(([name, value]) => (Array.isArray(value) ? value : [value]).forEach(item => {
            const input = document.createElement("input");
            input.type = "hidden";
            input.name = name;
            input.value = item ?? "";
            form.append(input);
        }));
        document.body.append(form);
        form.submit();
    };

    let draggedFolder = null;
    let draggedMessage = null;
    document.querySelectorAll(".mail-folder[draggable=true]").forEach(folder => {
        folder.addEventListener("dragstart", event => {
            draggedFolder = folder.dataset.folder;
            draggedMessage = null;
            event.dataTransfer.effectAllowed = "move";
            event.dataTransfer.setData("text/plain", draggedFolder);
            folder.classList.add("dragging");
        });
        folder.addEventListener("dragend", () => {
            draggedFolder = null;
            folder.classList.remove("dragging");
        });
    });

    document.querySelectorAll(".mail-message-row[data-message-uid]").forEach(message => {
        message.addEventListener("dragstart", event => {
            const checked = [...document.querySelectorAll(".mail-message-select:checked")].map(input => input.value);
            draggedMessage = { uid: checked.includes(message.dataset.messageUid) ? checked : [message.dataset.messageUid],
                source: message.dataset.folder };
            draggedFolder = null;
            event.dataTransfer.effectAllowed = "move";
            event.dataTransfer.setData("text/plain", draggedMessage.uid);
            message.classList.add("dragging");
        });
        message.addEventListener("dragend", () => {
            draggedMessage = null;
            message.classList.remove("dragging");
        });
    });

    document.querySelectorAll(".mail-folder[data-folder], [data-drop-root]").forEach(target => {
        target.addEventListener("dragover", event => {
            const destination = target.dataset.folder;
            if (draggedMessage ? !destination || destination === draggedMessage.source
                    : !draggedFolder || destination === draggedFolder) return;
            event.preventDefault();
            target.classList.add("drag-over");
        });
        target.addEventListener("dragleave", () => target.classList.remove("drag-over"));
        target.addEventListener("drop", event => {
            event.preventDefault();
            event.stopPropagation();
            target.classList.remove("drag-over");
            const csrf = document.querySelector("[data-csrf]")?.dataset.csrf;
            if (draggedMessage && csrf) {
                const message = draggedMessage;
                draggedMessage = null;
                post("messageMove", { ...message, target: target.dataset.folder }, csrf);
            } else if (draggedFolder && csrf) {
                const folder = draggedFolder;
                draggedFolder = null;
                post("folderMove", { folder, parent: target.dataset.folder || "" }, csrf);
            }
        });
    });

    const child = document.querySelector("#mail-folder-child");
    child?.addEventListener("click", async () => {
        const { value: name } = await Swal.fire({
            title: child.dataset.folder ? "Nueva subcarpeta" : document.querySelector('[data-do="newFolder"]').title,
            input: "text",
            inputLabel: child.dataset.folder ? `Dentro de ${child.dataset.folder}` : "",
            showCancelButton: true,
            confirmButtonText: "Crear",
            cancelButtonText: "Cancelar"
        });
        if (name?.trim()) post("folderCreate", { parent: child.dataset.folder, name: name.trim() }, child.dataset.csrf);
    });

    const rename = document.querySelector("#mail-folder-rename");
    rename?.addEventListener("click", async () => {
        const { value: name } = await Swal.fire({
            title: "Renombrar carpeta",
            input: "text",
            inputLabel: "Nuevo nombre",
            showCancelButton: true,
            confirmButtonText: "Renombrar",
            cancelButtonText: "Cancelar"
        });
        if (name?.trim()) post("folderRename", { folder: rename.dataset.folder, name: name.trim() }, rename.dataset.csrf);
    });

    const remove = document.querySelector("#mail-folder-delete");
    remove?.addEventListener("click", async () => {
        const result = await Swal.fire({
            title: "¿Eliminar carpeta?",
            text: "Se eliminará la carpeta y todo su contenido.",
            icon: "warning",
            showCancelButton: true,
            confirmButtonText: "Eliminar",
            cancelButtonText: "Cancelar",
            confirmButtonColor: "#b52f3a"
        });
        if (result.isConfirmed)
            post("folderDelete", { folder: remove.dataset.folder }, remove.dataset.csrf);
    });

    const emptyTrash = document.querySelector("#mail-folder-empty-trash");
    emptyTrash?.addEventListener("click", async () => {
        const result = await Swal.fire({
            title: "¿Vaciar la Papelera?",
            text: "Todos los mensajes se eliminarán definitivamente.",
            icon: "warning",
            showCancelButton: true,
            confirmButtonText: "Vaciar Papelera",
            cancelButtonText: "Cancelar",
            confirmButtonColor: "#b52f3a"
        });
        if (result.isConfirmed)
            post("folderEmptyTrash", { folder: emptyTrash.dataset.folder }, emptyTrash.dataset.csrf);
    });

    const folderMenu = document.querySelector("#mail-folder-menu");
    const closeFolderMenu = () => folderMenu?.classList.remove("open");
    document.querySelectorAll(".mail-folder[data-folder]").forEach(folder => {
        folder.addEventListener("contextmenu", event => {
            if (folder.dataset.folder.toUpperCase() === "INBOX") return;
            if (folder.classList.contains("mail-folder-system") && !folder.classList.contains("mail-folder-trash")) return;
            event.preventDefault();
            document.querySelector("#mail-contact-menu")?.classList.remove("open");
            child.dataset.folder = rename.dataset.folder = remove.dataset.folder = folder.dataset.folder;
            child.dataset.csrf = rename.dataset.csrf = remove.dataset.csrf = folderMenu.dataset.csrf;
            const trash = folder.classList.contains("mail-folder-trash");
            const system = folder.classList.contains("mail-folder-system");
            child.hidden = rename.hidden = remove.hidden = system;
            emptyTrash.hidden = !trash;
            emptyTrash.dataset.folder = folder.dataset.folder;
            emptyTrash.dataset.csrf = folderMenu.dataset.csrf;
            folderMenu.classList.add("open");
            folderMenu.style.left = `${Math.min(event.clientX, window.innerWidth - 200)}px`;
            folderMenu.style.top = `${Math.min(event.clientY, window.innerHeight - 100)}px`;
        });
    });
    document.addEventListener("click", closeFolderMenu);
    document.addEventListener("keydown", event => {
        if (event.key === "Escape") closeFolderMenu();
    });
    window.addEventListener("scroll", closeFolderMenu, true);

    const contactMenu = document.querySelector("#mail-contact-menu");
    const createContact = document.querySelector("#mail-contact-create");
    const spamAddress = document.querySelector("#mail-spam-address");
    const spamDomain = document.querySelector("#mail-spam-domain");
    let spamEmails = [];
    const closeContactMenu = () => contactMenu?.classList.remove("open");
    document.querySelectorAll(".mail-contact-source[data-contact-email]").forEach(contact => {
        contact.addEventListener("contextmenu", event => {
            if (!contact.dataset.contactEmail) return;
            event.preventDefault();
            closeFolderMenu();
            createContact.dataset.name = contact.getAttribute("aria-label");
            createContact.dataset.email = contact.dataset.contactEmail;
            const row = contact.closest(".mail-message-row");
            spamEmails = row?.querySelector(".mail-message-select")?.checked
                ? [...document.querySelectorAll(".mail-message-select:checked")]
                    .map(input => input.closest(".mail-message-row").querySelector(".mail-contact-source")?.dataset.contactEmail)
                    .filter(Boolean)
                : [contact.dataset.contactEmail];
            contactMenu.classList.add("open");
            contactMenu.style.left = `${Math.min(event.clientX, window.innerWidth - 200)}px`;
            contactMenu.style.top = `${Math.min(event.clientY, window.innerHeight - contactMenu.offsetHeight)}px`;
        });
    });
    createContact?.addEventListener("click", () => post("contactSave", {
        id: "", name: createContact.dataset.name, email: createContact.dataset.email
    }, contactMenu.dataset.csrf));
    const markSpam = (button, scope) => button?.addEventListener("click", async () => {
        const senders = new Map(spamEmails.map(email => {
            email = email.trim().toLowerCase();
            return [scope === "DOMAIN" ? email.split("@").pop() : email, email];
        }));
        const value = [...senders.keys()].join(", ");
        const result = await Swal.fire({
            title: scope === "DOMAIN" ? "¿Marcar los dominios como spam?" : "¿Marcar las direcciones como spam?",
            text: `${value} se enviará a Spam para todos los usuarios.`,
            icon: "warning",
            showCancelButton: true,
            confirmButtonText: "Marcar como spam",
            cancelButtonText: "Cancelar",
            confirmButtonColor: "#b52f3a"
        });
        if (result.isConfirmed) post("spamGlobalSave", { email: [...senders.values()], scope }, contactMenu.dataset.csrf);
    });
    markSpam(spamAddress, "ADDRESS");
    markSpam(spamDomain, "DOMAIN");
    document.addEventListener("click", closeContactMenu);
    document.addEventListener("keydown", event => {
        if (event.key === "Escape") closeContactMenu();
    });
    window.addEventListener("scroll", closeContactMenu, true);

    const bulkForm = document.querySelector("#mail-bulk-form");
    const selectAll = document.querySelector("#mail-select-all");
    const deleteSelected = document.querySelector("#mail-delete-selected");
    const selections = [...document.querySelectorAll(".mail-message-select")];
    const updateSelection = () => {
        const count = selections.filter(input => input.checked).length;
        if (selectAll) {
            selectAll.checked = count === selections.length;
            selectAll.indeterminate = count > 0 && count < selections.length;
        }
        if (deleteSelected) deleteSelected.disabled = count === 0;
    };
    selectAll?.addEventListener("change", () => {
        selections.forEach(input => input.checked = selectAll.checked);
        updateSelection();
    });
    selections.forEach(input => input.addEventListener("change", updateSelection));
    bulkForm?.addEventListener("submit", async event => {
        event.preventDefault();
        const count = selections.filter(input => input.checked).length;
        if (!count) return;
        const result = await Swal.fire({
            title: `¿Eliminar ${count} mensaje${count === 1 ? "" : "s"}?`,
            text: "En Papelera la eliminación será definitiva.",
            icon: "warning",
            showCancelButton: true,
            confirmButtonText: "Eliminar",
            cancelButtonText: "Cancelar",
            confirmButtonColor: "#b52f3a"
        });
        if (result.isConfirmed) bulkForm.submit();
    });
    document.querySelector(".mail-message-delete-form")?.addEventListener("submit", async event => {
        event.preventDefault();
        const form = event.currentTarget;
        const result = await Swal.fire({
            title: "¿Eliminar este mensaje?",
            text: "En Papelera la eliminación será definitiva.",
            icon: "warning",
            showCancelButton: true,
            confirmButtonText: "Eliminar",
            cancelButtonText: "Cancelar",
            confirmButtonColor: "#b52f3a"
        });
        if (result.isConfirmed) form.submit();
    });

    const contactPicker = document.querySelector("#mail-contact-picker");
    const contactSearch = document.querySelector("#mail-contact-search");
    let contactTarget = null;
    let replaceContactToken = false;
    const filterContacts = query => {
        let matches = 0;
        document.querySelectorAll(".mail-contact-item").forEach(contact => {
            contact.hidden = query && !contact.textContent.toLowerCase().includes(query);
            if (!contact.hidden) matches++;
        });
        return matches;
    };
    const closeContacts = () => {
        contactPicker?.classList.remove("open");
        document.querySelectorAll(".mail-contact-open").forEach(button => button.setAttribute("aria-expanded", "false"));
    };
    document.querySelectorAll(".mail-contact-open").forEach(button => button.addEventListener("click", () => {
        contactTarget = document.querySelector(`#${button.dataset.contactTarget}`);
        replaceContactToken = false;
        filterContacts("");
        document.querySelectorAll(".mail-contact-open").forEach(item => item.setAttribute("aria-expanded", "false"));
        button.setAttribute("aria-expanded", "true");
        contactPicker.classList.add("open");
        contactSearch.focus();
    }));
    document.querySelector("#mail-contact-close")?.addEventListener("click", closeContacts);
    document.querySelectorAll(".mail-contact-item").forEach(contact => contact.addEventListener("click", () => {
        if (!contactTarget) return;
        const values = contactTarget.value.split(",").map(value => value.trim()).filter(Boolean);
        if (replaceContactToken && values.length) values.pop();
        if (!values.some(value => value.toLowerCase() === contact.dataset.contactEmail.toLowerCase()))
            values.push(contact.dataset.contactEmail);
        contactTarget.value = values.join(", ");
        replaceContactToken = false;
        closeContacts();
        contactTarget.focus();
    }));
    contactSearch?.addEventListener("input", () => {
        const query = contactSearch.value.toLowerCase().trim();
        filterContacts(query);
    });
    document.querySelectorAll(".mail-recipient-input").forEach(input => input.addEventListener("input", () => {
        const query = input.value.split(",").pop().trim().toLowerCase();
        contactTarget = input;
        replaceContactToken = Boolean(query);
        contactSearch.value = query;
        const matches = query ? filterContacts(query) : 0;
        contactPicker?.classList.toggle("open", matches > 0);
    }));
    document.addEventListener("keydown", event => {
        if (event.key === "Escape") closeContacts();
    });

    const composeForm = document.querySelector(".mail-compose-form");
    let draftReady = new URLSearchParams(window.location.search).get("action") !== "editDraft";
    let draftChanged = false;
    let draftRevision = 0;
    let lastActivity = 0;
    let savingDraft = null;
    let submitting = false;
    const composeNotice = composeForm ? document.createElement("p") : null;
    const postCompose = async body => {
        const response = await fetch(composeForm.getAttribute("action"), {method: "POST", body,
            credentials: "same-origin", headers: {Accept: "application/json"}});
        if (response.redirected || response.status === 401 || response.status === 403)
            throw new Error("La sesión terminó. El último borrador guardado está en Borradores; el texto y los adjuntos actuales siguen aquí.");
        if (!response.headers.get("Content-Type")?.includes("application/json"))
            throw new Error("No fue posible confirmar la operación. El mensaje sigue aquí; si intentabas enviarlo, revisa Enviados antes de repetir.");
        const result = await response.json();
        if (!response.ok) throw new Error(result.error || "No fue posible completar la operación. El mensaje sigue aquí.");
        return result;
    };
    const composeError = error => {
        composeNotice.textContent = error instanceof TypeError
            ? "No fue posible conectar. Conserva esta página abierta; si intentabas enviar, revisa Enviados antes de repetir."
            : error.message;
        composeNotice.className = "alert alert-danger";
    };
    const composeData = action => {
        if (format?.value === "html") syncHtml();
        const data = new FormData(composeForm);
        // File parts avoid Tomcat's form-field size limit for the message body.
        data.set("body", new Blob([data.get("body") || ""], {type: "text/plain;charset=UTF-8"}), "body.txt");
        data.set("action", action);
        return data;
    };
    const rememberDraft = () => {
        const url = new URL(window.location.href);
        url.searchParams.set("action", "editDraft");
        url.searchParams.set("draftId", composeForm.elements.draftId.value);
        url.searchParams.delete("uid");
        window.history.replaceState(null, "", url);
    };
    const saveAutomatically = async () => {
        if (!draftReady || !draftChanged || submitting || savingDraft) return;
        const revision = draftRevision;
        const data = composeData("saveDraft");
        composeNotice.textContent = "Guardando borrador…";
        savingDraft = postCompose(data);
        try {
            await savingDraft;
            rememberDraft();
            if (revision === draftRevision) draftChanged = false;
            composeNotice.className = "text-muted";
            composeNotice.textContent = draftChanged ? "Cambios pendientes de guardar…" : "Borrador guardado";
        } catch (error) { composeError(error); }
        finally {
            savingDraft = null;
            if (revision !== draftRevision) void saveAutomatically();
        }
    };
    if (composeForm) {
        composeNotice.className = "text-muted";
        composeNotice.setAttribute("role", "alert");
        composeNotice.textContent = draftReady ? "El borrador se guardará automáticamente." : "Cargando borrador…";
        composeForm.prepend(composeNotice);
        composeForm.addEventListener("invalid", event => {
            event.preventDefault();
            const field = event.target;
            const name = field.name === "body" ? "Contenido" : field.labels?.[0]?.textContent || "Para";
            composeError(new Error(`${name}: ${field.validationMessage}`));
            field.focus();
            composeNotice.scrollIntoView({block: "nearest"});
        }, true);
        let saveTimer;
        const changed = () => {
            if (!draftReady) return;
            draftChanged = true;
            draftRevision++;
            lastActivity = Date.now();
            window.clearTimeout(saveTimer);
            saveTimer = window.setTimeout(saveAutomatically, 2000);
        };
        composeForm.addEventListener("input", changed);
        composeForm.addEventListener("change", changed);
        composeForm.addEventListener("click", changed);
        composeForm.addEventListener("keydown", () => { lastActivity = Date.now(); });
        window.setInterval(async () => {
            if (!draftReady || submitting || savingDraft || Date.now() - lastActivity >= 30_000) return;
            if (draftChanged) { await saveAutomatically(); return; }
            if (Date.now() - lastActivity < 30_000) {
                try { await postCompose(new URLSearchParams({action: "composeSession", csrf: composeForm.elements.csrf.value})); }
                catch (error) { composeError(error); }
            }
        }, 15_000);
        window.addEventListener("beforeunload", event => {
            if (draftChanged || savingDraft || submitting) { event.preventDefault(); event.returnValue = ""; }
        });
        composeForm.addEventListener("submit", async event => {
            event.preventDefault();
            if (!draftReady || submitting) return;
            submitting = true;
            const controls = Array.from(composeForm.querySelectorAll("input, textarea, button, select"));
            const button = event.submitter || composeForm.querySelector('button[value="sendMessage"]');
            const label = button?.innerHTML;
            try {
                const action = event.submitter?.value || "sendMessage";
                const data = composeData(action);
                controls.forEach(control => { control.disabled = true; });
                visualEditor?.setAttribute("contenteditable", "false");
                composeForm.setAttribute("aria-busy", "true");
                if (button) button.innerHTML = '<span class="spinner-border spinner-border-sm" aria-hidden="true"></span> '
                    + (action === "sendMessage" ? "Enviando…" : "Guardando…");
                if (savingDraft) { try { await savingDraft; } catch (_) { /* Retry with the current content. */ } }
                if (action === "sendMessage") {
                    const validation = await fetch(composeForm.getAttribute("action"), {method: "POST",
                        body: new URLSearchParams({action: "validateRecipients", csrf: data.get("csrf"),
                            to: data.get("to"), cc: data.get("cc"), bcc: data.get("bcc")}),
                        credentials: "same-origin", headers: {Accept: "application/json"}});
                    if (validation.redirected || !validation.headers.get("Content-Type")?.includes("application/json"))
                        throw new Error("Comprueba tu sesión. Tu mensaje sigue aquí y el último guardado está en Borradores.");
                    const result = await validation.json();
                    if (!validation.ok) throw new Error(result.error || "No fue posible validar los destinatarios.");
                }
                const result = await postCompose(data);
                draftChanged = false;
                submitting = false;
                window.location.assign(result.redirect);
            } catch (error) {
                composeError(error);
                composeNotice.scrollIntoView({block: "nearest"});
                controls.forEach(control => { control.disabled = false; });
                visualEditor?.setAttribute("contenteditable", "true");
                composeForm.removeAttribute("aria-busy");
                if (button) button.innerHTML = label;
            } finally { submitting = false; }
        });
    }

    const editor = document.querySelector("#mail-compose-body");
    const visualEditor = document.querySelector("#mail-html-editor");
    const format = document.querySelector("#mail-compose-format");
    const markdownFormat = document.querySelector("#mail-format-markdown");
    const htmlFormat = document.querySelector("#mail-format-html");
    const syncHtml = () => {
        if (!editor || !visualEditor) return;
        const content = visualEditor.cloneNode(true);
        content.querySelectorAll("img[data-cid]").forEach(image => {
            image.src = "cid:" + image.dataset.cid;
            image.removeAttribute("data-cid");
        });
        editor.value = content.innerHTML;
    };
    if (editor && visualEditor) visualEditor.innerHTML = editor.value;
    const setFormat = () => {
        if (!editor || !visualEditor || !format) return;
        const html = format.value === "html";
        editor.required = !html;
        markdownFormat?.classList.toggle("btn-primary", !html);
        markdownFormat?.classList.toggle("btn-light", html);
        htmlFormat?.classList.toggle("btn-primary", html);
        htmlFormat?.classList.toggle("btn-light", !html);
        visualEditor.classList.toggle("d-none", !html);
        editor.classList.toggle("d-none", html);
        editor.setAttribute("aria-label", "Contenido Markdown");
    };
    markdownFormat?.addEventListener("click", () => { syncHtml(); format.value = "markdown"; setFormat(); });
    htmlFormat?.addEventListener("click", () => {
        if (format.value === "markdown") visualEditor.textContent = editor.value;
        format.value = "html";
        setFormat();
    });
    visualEditor?.addEventListener("input", syncHtml);
    visualEditor?.closest("form")?.addEventListener("submit", () => { if (format.value === "html") syncHtml(); });
    setFormat();
    const markdown = {
        bold: ["**", "**"], italic: ["_", "_"], heading: ["## ", ""], list: ["- ", ""],
        link: ["[", "](https://)"],
        table: ["<table><thead><tr><th>Columna 1</th><th>Columna 2</th></tr></thead><tbody><tr><td>Dato 1</td><td>Dato 2</td></tr></tbody></table>", ""]
    };
    document.querySelectorAll("[data-md]").forEach(button => button.addEventListener("click", () => {
        if (!editor || !format) return;
        if (format.value === "markdown") {
            const [before, after] = markdown[button.dataset.md];
            const start = editor.selectionStart;
            const end = editor.selectionEnd;
            const selected = editor.value.slice(start, end) || (button.dataset.md === "link" ? "texto" : "");
            editor.setRangeText(before + selected + after, start, end, "end");
            editor.focus();
            return;
        }
        visualEditor?.focus();
        const command = { bold: "bold", italic: "italic", heading: "formatBlock", list: "insertUnorderedList" }[button.dataset.md];
        if (command) document.execCommand(command, false, button.dataset.md === "heading" ? "h2" : null);
        else if (button.dataset.md === "table") document.execCommand("insertHTML", false,
            "<table><thead><tr><th>Columna 1</th><th>Columna 2</th></tr></thead><tbody><tr><td>Dato 1</td><td>Dato 2</td></tr></tbody></table><p><br></p>");
        else {
            const url = prompt("Dirección del enlace (https:// o mailto:)", "https://");
            if (url && /^(https?:|mailto:)/i.test(url)) document.execCommand("createLink", false, url);
        }
        syncHtml();
    }));
    const attachments = document.querySelector("#mail-compose-attachments");
    const attachmentList = document.querySelector("#mail-compose-attachment-list");
    if (attachments && attachmentList) {
        attachmentList.setAttribute("aria-live", "polite");
        let files = [];
        const renderAttachments = () => {
            const transfer = new DataTransfer();
            attachmentList.replaceChildren();
            files.forEach((file, index) => {
                transfer.items.add(file);
                const item = document.createElement("span");
                item.className = "mail-attachment";
                item.append(document.createTextNode(file.name + " "));
                const remove = document.createElement("button");
                remove.type = "button";
                remove.className = "btn btn-light";
                remove.textContent = "Quitar";
                remove.setAttribute("aria-label", "Quitar " + file.name);
                remove.addEventListener("click", () => {
                    files.splice(index, 1);
                    renderAttachments();
                    attachments.focus();
                });
                item.append(remove);
                attachmentList.append(item);
            });
            attachments.files = transfer.files;
        };
        attachments.addEventListener("change", () => {
            files.push(...attachments.files);
            renderAttachments();
        });
    }
    const images = document.querySelector("#mail-compose-images");
    document.querySelector("#mail-insert-image")?.addEventListener("click", () => images?.click());
    images?.addEventListener("change", () => {
        if (!visualEditor) return;
        visualEditor.querySelectorAll("img[data-cid]").forEach(image => image.remove());
        Array.from(images.files).forEach((file, index) => {
            const cid = `inline-${index + 1}@gator-mail`;
            const image = visualEditor.querySelector(`img[src="cid:${cid}"]`) || document.createElement("img");
            const existing = image.parentNode;
            image.src = URL.createObjectURL(file);
            image.alt = file.name;
            image.dataset.cid = `inline-${index + 1}@gator-mail`;
            if (!existing) visualEditor.append(image);
        });
        syncHtml();
    });
    if (composeForm && !draftReady) {
        const controls = Array.from(composeForm.querySelectorAll("input, textarea, button, select"));
        controls.forEach(control => { control.disabled = true; });
        visualEditor?.setAttribute("contenteditable", "false");
        postCompose(new URLSearchParams({action: "draftData", csrf: composeForm.elements.csrf.value,
            uid: new URLSearchParams(window.location.search).get("uid") || "",
            draftId: new URLSearchParams(window.location.search).get("draftId") || ""})).then(draft => {
            for (const name of ["draftId", "to", "cc", "bcc", "subject"]) composeForm.elements[name].value = draft[name];
            if (composeForm.elements.includeSignature) composeForm.elements.includeSignature.checked = draft.includeSignature;
            editor.value = draft.body;
            visualEditor.innerHTML = draft.body;
            format.value = "html";
            setFormat();
            for (const inline of [false, true]) {
                const transfer = new DataTransfer();
                for (const upload of draft.uploads.filter(file => file.inline === inline)) {
                    const bytes = Uint8Array.from(atob(upload.data), character => character.charCodeAt(0));
                    transfer.items.add(new File([bytes], upload.name, {type: upload.type}));
                }
                const input = inline ? images : attachments;
                input.files = transfer.files;
                input.dispatchEvent(new Event("change", {bubbles: true}));
            }
            controls.forEach(control => { control.disabled = false; });
            visualEditor.setAttribute("contenteditable", "true");
            draftReady = true;
            rememberDraft();
            composeNotice.textContent = "Borrador guardado";
        }).catch(composeError);
    }
})();

// Presentation enhancements reuse the existing forms, permissions and URLs.
(() => {
    document.documentElement.classList.add('mail-ui-ready');
    const toggle = document.getElementById('mail-navigation-toggle');
    if (toggle) toggle.addEventListener('click', () => {
        const open = document.documentElement.classList.toggle('mail-navigation-open');
        toggle.setAttribute('aria-expanded', String(open));
    });
    document.addEventListener('keydown', event => {
        if (event.key === 'Escape' && toggle) {
            document.documentElement.classList.remove('mail-navigation-open');
            toggle.setAttribute('aria-expanded', 'false');
        }
    });
    document.getElementById('mail-navigation-close')?.addEventListener('click', () => {
        document.documentElement.classList.remove('mail-navigation-open');
        toggle?.setAttribute('aria-expanded', 'false');
        toggle?.focus();
    });
    document.querySelectorAll('.gm-search-clear').forEach(button => button.addEventListener('click', () => {
        const input = button.parentElement.querySelector('input[name="q"]');
        input.value = '';
        input.dispatchEvent(new Event('input', {bubbles: true}));
        input.focus();
    }));
    const main = document.getElementById('mail-content-area');
    if (main) main.tabIndex = -1;
    const list = document.getElementById('mail-list-panel');
    if (list && !list.classList.contains("pool") && !document.getElementById('mail-reader-panel')) {
        const empty = document.createElement('section');
        empty.className = 'card mail-panel mail-reader-empty';
        const title = document.createElement('h2');
        title.textContent = 'Tu correo, en contexto';
        const copy = document.createElement('p');
        copy.textContent = 'Selecciona un mensaje para leerlo aquí. Tu listado y tus carpetas seguirán a la vista.';
        empty.append(title, copy);
        list.after(empty);
    }
    const locationQuery = new URLSearchParams(window.location.search);
    if (document.getElementById('mail-reader-panel') && locationQuery.get('reader') === 'full') {
        main?.classList.add('mail-reader-full');
    }
    let previewTimer;
    document.querySelectorAll('.mail-message-link').forEach(link => {
        const target = new URL(link.href);
        if (target.searchParams.get('action')) return;
        link.addEventListener('click', event => {
            if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
            window.clearTimeout(previewTimer);
            if (event.detail === 0) return;
            // Wait for the second click before navigating away from the list.
            event.preventDefault();
            previewTimer = window.setTimeout(() => window.location.assign(link.href), 400);
        });
        link.addEventListener('dblclick', event => {
            if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
            event.preventDefault();
            window.clearTimeout(previewTimer);
            target.searchParams.set('reader', 'full');
            window.location.assign(target.href);
        });
    });
    document.querySelectorAll('.mail-sidebar a[href]').forEach(link => {
        const target = new URL(link.href);
        const action = locationQuery.get('action') || '';
        if ((target.searchParams.get('action') || '') === action
                && target.searchParams.get('section') === locationQuery.get('section')
                && target.searchParams.get('folder') === locationQuery.get('folder')) {
            link.classList.add('active');
            link.setAttribute('aria-current', 'page');
        }
    });
    document.querySelectorAll('.mail-admin-list > form.mail-admin-row:not(.mail-admin-new):not(.mail-user-create):not(.mail-global-spam-row), .mail-admin-list > form.mail-filter-rule-form').forEach(form => {
        const record = document.createElement('details');
        record.className = 'mail-record';
        const summary = document.createElement('summary');
        const name = form.elements.name?.value || form.elements.user?.value || 'Registro';
        const email = form.elements.email?.value || form.elements.value?.value || '';
        summary.textContent = name + (email ? ' · ' + email : '');
        form.before(record);
        record.append(summary, form);
    });
    const contacts = [...document.querySelectorAll('.mail-record:has(.mail-admin-contact)')];
    if (contacts.length) {
        const searchLabel = document.createElement('label');
        searchLabel.className = 'mail-directory-search';
        searchLabel.textContent = 'Buscar contactos';
        const search = document.createElement('input');
        search.type = 'search'; search.className = 'form-control'; search.placeholder = 'Nombre o correo';
        searchLabel.append(search);
        const group = contacts[0].parentElement;
        group.before(searchLabel);
        const empty = document.createElement('p');
        empty.className = 'mail-contact-empty'; empty.textContent = 'No se encontraron contactos.'; empty.hidden = true;
        group.after(empty);
        search.addEventListener('input', () => {
            const term = search.value.trim().toLocaleLowerCase('es');
            contacts.forEach(record => record.hidden = !record.querySelector('summary').textContent.toLocaleLowerCase('es').includes(term));
            empty.hidden = contacts.some(record => !record.hidden);
        });
    }
    const calendar = document.querySelector('.mail-agenda-scroll');
    if (calendar) {
        const button = document.createElement('button');
        button.type = 'button'; button.className = 'btn btn-outline-primary'; button.textContent = 'Ver agenda';
        button.setAttribute('aria-pressed', 'false');
        calendar.closest('.mail-panel').querySelector('.mail-header-actions').append(button);
        const days = Array.from(calendar.querySelectorAll('.mail-agenda-day'));
        const title = calendar.closest('.mail-panel').querySelector('.mail-eyebrow');
        const setView = (agenda, selectedDay) => {
            calendar.classList.toggle('is-agenda', agenda);
            calendar.classList.toggle('is-day', Boolean(selectedDay));
            days.forEach(day => day.classList.toggle('is-selected', day === selectedDay));
            button.setAttribute('aria-pressed', String(agenda));
            button.textContent = agenda ? 'Ver mes' : 'Ver agenda';
            title.textContent = selectedDay ? 'Agenda del día ' + selectedDay.querySelector('.mail-agenda-number').textContent : 'Agenda';
            if (selectedDay) selectedDay.querySelector('.mail-agenda-event').focus();
        };
        button.addEventListener('click', () => setView(!calendar.classList.contains('is-agenda')));
        days.forEach(day => {
            const count = day.querySelectorAll('.mail-agenda-event').length;
            if (count <= 2) return;
            const more = document.createElement('button');
            more.type = 'button'; more.className = 'mail-agenda-more'; more.textContent = '+' + (count - 2) + ' más';
            more.setAttribute('aria-label', 'Ver los ' + count + ' eventos del día ' + day.querySelector('.mail-agenda-number').textContent);
            more.addEventListener('click', () => setView(true, day));
            day.append(more);
        });
    }
})();

(() => {
    const recent = document.getElementById('mail-rank-recent');
    const history = document.getElementById('mail-rank-history');
    if (!recent || !history) return;
    const show = historic => {
        document.getElementById('mail-recentSenders').hidden = historic;
        document.getElementById('mail-historicSenders').classList.toggle('gm-is-visible', historic);
        recent.classList.toggle('gm-primary', !historic);
        history.classList.toggle('gm-primary', historic);
        recent.setAttribute('aria-expanded', String(!historic));
        history.setAttribute('aria-expanded', String(historic));
    };
    recent.addEventListener('click', () => show(false));
    history.addEventListener('click', () => show(true));
})();
