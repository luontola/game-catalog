import {getEntityInfo, spreadsheetCell} from './spreadsheet-dom.js'

// Context menu for spreadsheet cells.
// It is a popover, so the browser closes it when the user clicks outside it or presses Escape.
const contextMenu = document.getElementById('context-menu')
if (contextMenu) {
    // The row which was right-clicked to open the context menu
    let currentRow = null

    function openContextMenu(x, y, row) {
        currentRow = row
        // The popover is in the top layer with fixed positioning, so it uses viewport coordinates
        contextMenu.style.left = `${x}px`
        contextMenu.style.top = `${y}px`
        if (!contextMenu.matches(':popover-open')) {
            contextMenu.showPopover()
        }
    }

    contextMenu.addEventListener('toggle', (e) => {
        if (e.newState === 'closed') {
            currentRow = null
        }
    })

    function deleteRow(row, confirmed) {
        const {entityType, entityId} = getEntityInfo(row)
        htmx.ajax('POST', `/spreadsheet/${entityType}/${entityId}/delete${confirmed ? '?confirm=true' : ''}`, {
            target: row,
            swap: 'delete'
        })
    }

    contextMenu.querySelector('#context-menu-delete').addEventListener('click', () => {
        if (!currentRow) {
            return
        }
        deleteRow(currentRow, false)
        contextMenu.hidePopover()
    })

    // Deleting a row which other rows refer to needs a confirmation.
    // The server's response has the question, and errors.js doesn't show it as an error.
    document.addEventListener('htmx:response:error', (e) => {
        const ctx = e.detail.ctx
        if (ctx.response.headers.get('Confirm-Delete') !== 'true') {
            return
        }
        ctx.swap = 'none'
        const row = ctx.target
        // After the response is handled, so that the dialog doesn't block htmx
        setTimeout(() => {
            if (row.isConnected && confirm(ctx.text)) {
                deleteRow(row, true)
            }
        }, 0)
    })

    // Open context menu by right-clicking a table cell
    document.addEventListener('contextmenu', (e) => {
        const cell = e.target.closest(spreadsheetCell)
        if (!cell) {
            return
        }
        const row = cell.closest('tr')
        // Don't show context menu for rows in edit mode
        if (row.classList.contains('editing')) {
            return
        }
        e.preventDefault()
        if (e.buttons === 0) {
            openContextMenu(e.clientX, e.clientY, row)
        } else {
            // The event came on mouse down (e.g. on macOS), so the mouse button is still pressed.
            // If we opened the popover now, releasing the button would close it in Firefox and WebKit:
            // their pointerup targets the cell under the popover, which light dismisses the popover
            // as a click outside it. (Chromium targets the popover, because it is under the pointer.)
            // So we open the popover after the release.
            document.addEventListener('pointerup', () => {
                setTimeout(() => openContextMenu(e.clientX, e.clientY, row), 0)
            }, {once: true})
        }
    })
}
