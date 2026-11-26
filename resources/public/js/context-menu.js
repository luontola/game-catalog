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

    contextMenu.querySelector('#context-menu-delete').addEventListener('click', () => {
        if (!currentRow) {
            return
        }
        const {entityType, entityId} = getEntityInfo(currentRow)
        htmx.ajax('POST', `/spreadsheet/${entityType}/${entityId}/delete`, {
            target: currentRow,
            swap: 'delete'
        })
        contextMenu.hidePopover()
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
            // On Firefox, releasing the mouse button would light dismiss the popover, so we open it after the release.
            document.addEventListener('pointerup', () => {
                setTimeout(() => openContextMenu(e.clientX, e.clientY, row), 0)
            }, {once: true})
        }
    })
}
