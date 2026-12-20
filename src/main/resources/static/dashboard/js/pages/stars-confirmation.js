(function () {
    "use strict";
    const dialog = document.getElementById("stars-dialog");
    const cancel = document.getElementById("stars-cancel");
    const confirm = document.getElementById("stars-confirm");
    let pending = false;

    window.confirmStarsAction = function (title, details) {
        if (pending || dialog.open || !dialog.showModal) return Promise.resolve(false);
        document.getElementById("stars-question").textContent = title;
        document.getElementById("stars-detail").textContent = details;
        confirm.textContent = title;
        confirm.disabled = true;
        dialog.showModal();
        pending = true;
        cancel.focus({ preventScroll: true });
        dialog.scrollTop = 0;
        return new Promise(resolve => {
            let accepted = false;
            // Do not turn the second tap of a double tap into a financial action.
            const timer = setTimeout(() => { confirm.disabled = false; }, 450);
            cancel.onclick = () => dialog.close();
            confirm.onclick = () => {
                if (!dialog.open || confirm.disabled) return;
                confirm.disabled = true;
                accepted = true;
                dialog.close();
            };
            dialog.addEventListener("close", () => {
                clearTimeout(timer);
                cancel.onclick = confirm.onclick = null;
                confirm.disabled = true;
                pending = false;
                resolve(accepted);
            }, { once: true });
        });
    };
}());
