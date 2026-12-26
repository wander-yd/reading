--[[
Where a reflowable book is open, as the progress files say it: the chapter
file and how far into it, and how far through the whole book.
]]
local Places = {}
Places.__index = Places

-- Before this version crengine gave no number to chapters that are not
-- declared as application/xhtml+xml.
local ALL_CHAPTERS_NUMBERED = 20240114

local function decodeEntities(text)
    text = text:gsub("&#x(%x+);", function(hex) return Places.utf8(tonumber(hex, 16)) end)
    text = text:gsub("&#(%d+);", function(number) return Places.utf8(tonumber(number)) end)
    return (text:gsub("&(%a+);", { lt = "<", gt = ">", quot = '"', apos = "'", amp = "&" }))
end

function Places.utf8(code)
    if code < 0x80 then return string.char(code) end
    local bytes, first = {}, 0x3F
    while code > first do
        table.insert(bytes, 1, string.char(0x80 + code % 0x40))
        code = math.floor(code / 0x40)
        first = math.floor(first / 2)
    end
    table.insert(bytes, 1, string.char((0xFE - 2 * first) % 0x100 + code))
    return table.concat(bytes)
end

local function attributes(text)
    local found = {}
    for name, _, value in text:gmatch("([%w:_%-%.]+)%s*=%s*([\"'])(.-)%2") do
        found[name] = decodeEntities(value)
    end
    return found
end

local function elements(xml)
    return xml:gsub("<!%-%-.-%-%->", ""):gmatch("<([%w:_%-%.]+)%s+([^>]*)>")
end

local function localName(name)
    return name:match("([^:]+)$")
end

--- The path in the zip that `href`, written in a file in `folder`, points to.
function Places.resolve(folder, href)
    href = href:gsub("#.*$", ""):gsub("%%(%x%x)", function(hex) return string.char(tonumber(hex, 16)) end)
    local parts = {}
    for part in ((href:sub(1, 1) == "/" and "" or folder) .. href):gmatch("[^/]+") do
        if part == ".." then
            table.remove(parts)
        elseif part ~= "." then
            table.insert(parts, part)
        end
    end
    return table.concat(parts, "/")
end

--- The chapter files of an EPUB in reading order, or nil when `read` finds none.
function Places.chapters(read)
    local container = read("META-INF/container.xml")
    if not container then return nil end
    local opf_path
    for name, text in elements(container) do
        if localName(name) == "rootfile" then
            opf_path = attributes(text)["full-path"]
            break
        end
    end
    local opf = opf_path and read(opf_path)
    if not opf then return nil end
    local folder = opf_path:match("^(.*/)") or ""
    local items, chapters = {}, {}
    for name, text in elements(opf) do
        local kind = localName(name)
        if kind == "item" then
            local item = attributes(text)
            if item.id and item.href then
                items[item.id] = { href = Places.resolve(folder, item.href), type = item["media-type"] }
            end
        elseif kind == "itemref" then
            local item = items[attributes(text).idref]
            if item then
                table.insert(chapters, { href = item.href, type = item.type, spine = #chapters + 1 })
            end
        end
    end
    return #chapters > 0 and chapters or nil
end

function Places:new(ui)
    local places = setmetatable({ ui = ui, document = ui.document }, self)
    local ok, chapters = pcall(Places.chapters, function(path)
        local content = ui.document:getDocumentFileContent(path)
        return content and content ~= "" and content or nil
    end)
    if ok and chapters then
        local dom_version = ui.doc_settings:readSetting("cre_dom_version") or ALL_CHAPTERS_NUMBERED
        places.numbered = {}
        for _, chapter in ipairs(chapters) do
            if dom_version >= ALL_CHAPTERS_NUMBERED or chapter.type == "application/xhtml+xml" then
                table.insert(places.numbered, chapter)
            end
        end
    end
    return places
end

function Places:isPaged()
    return self.ui.view.view_mode == "page"
end

--- Where the text now on the screen starts, and where the book ends.
function Places:current()
    if self:isPaged() then
        return self.document:getCurrentPage() - 1, self.document:getPageCount()
    end
    return self.document:getCurrentPos(), self.document.info.doc_height
end

--- Where a chapter starts and ends, in the same measure.
function Places:span(number)
    local function start(of)
        local xpointer = #self.numbered == 1 and "/body/DocFragment" or "/body/DocFragment[" .. of .. "]"
        if not self.document:isXPointerInDocument(xpointer) then return nil end
        if self:isPaged() then
            return self.document:getPageFromXPointer(xpointer) - 1
        end
        return self.document:getPosFromXPointer(xpointer)
    end
    local first = start(number)
    if not first then return nil end
    local _, last = self:current()
    if number < #self.numbered then
        last = start(number + 1) or last
    end
    return first, math.max(first, last)
end

local function share(part, whole)
    return whole > 0 and math.min(1, math.max(0, part / whole)) or 0
end

local function round(number)
    return math.floor(number * 1e6 + 0.5) / 1e6
end

function Places:get()
    local at, length = self:current()
    local place = { fraction = round(share(at, length)) }
    -- KOReader's own figure, which is 100 on the last page.
    place.percent = math.floor(100 * share(self.document:getCurrentPage(), self.document:getPageCount()))
    if self.numbered then
        local number = tostring(self.document:getXPointer()):match("^/body/DocFragment%[(%d+)%]")
        -- There is no number when there is only one chapter file.
        number = tonumber(number) or (#self.numbered == 1 and 1)
        local chapter = self.numbered[number]
        local first, last
        if chapter then
            first, last = self:span(number)
        end
        if first then
            place.href, place.spine = chapter.href, chapter.spine
            place.progression = round(share(at - first, last - first))
        end
    end
    return place
end

--- Turns to `place`, saved here or by another app.
function Places:go(place, Event)
    local target
    local _, length = self:current()
    for number, chapter in ipairs(place.href and place.progression and self.numbered or {}) do
        if chapter.href == place.href then
            local first, last = self:span(number)
            if first then
                target = first + place.progression * (last - first)
                if last > first then
                    -- Its end is still in the chapter.
                    target = math.min(target, last - 1)
                end
            end
            break
        end
    end
    target = target or place.fraction * length
    if self:isPaged() then
        -- The small addition makes up for what rounding took off.
        local page = math.floor(target + 1e-3) + 1
        self.ui:handleEvent(Event:new("GotoPage", math.min(length, math.max(1, page))))
    else
        self.ui:handleEvent(Event:new("GotoPercent", 100 * share(target, length)))
    end
end

return Places
