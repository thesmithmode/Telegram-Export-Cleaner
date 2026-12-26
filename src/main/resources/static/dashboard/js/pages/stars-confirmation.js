(function () {
    "use strict";
    const dialog = document.getElementById("stars-dialog");
    const cancel = document.getElementById("stars-cancel");
    const confirm = document.getElementById("stars-confirm");
    const reason = document.getElementById("stars-revoke-reason");
    const field = document.getElementById("stars-revoke-field");
    let pending = false;

    // Returns false on cancellation, otherwise true or the reviewed reason.
    window.confirmStarsAction = function (title, details, { requireReason = false, destructive = false } = {}) {
        if (pending || dialog.open || !dialog.showModal) return Promise.resolve(false);
        document.getElementById("stars-question").textContent = title;
        document.getElementById("stars-detail").textContent = details;
        confirm.textContent = title;
        confirm.className = destructive ? "btn btn--destructive" : "btn btn--primary";
        confirm.disabled = true;
        field.hidden = !requireReason;
        reason.value = "";
        reason.disabled = !requireReason;
        dialog.showModal();
        pending = true;
        cancel.focus({ preventScroll: true });
        dialog.scrollTop = 0;
        return new Promise(resolve => {
            let accepted = false;
            // Do not turn the second tap of a double tap into a financial action.
            let ready = false;
            function validate() {
                confirm.disabled = !ready || (requireReason && !reason.value.trim());
            }
            reason.oninput = validate;
            const timer = setTimeout(() => { ready = true; validate(); }, 450);
            cancel.onclick = () => dialog.close();
            confirm.onclick = () => {
                if (!dialog.open || confirm.disabled) return;
                confirm.disabled = true;
                accepted = requireReason ? reason.value.trim() : true;
                dialog.close();
            };
            dialog.addEventListener("close", () => {
                clearTimeout(timer);
                reason.oninput = null;
                reason.value = "";
                field.hidden = true;
                cancel.onclick = confirm.onclick = null;
                confirm.disabled = true;
                pending = false;
                resolve(accepted);
            }, { once: true });
        });
    };
}());
