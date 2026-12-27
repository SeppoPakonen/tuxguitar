-- AutoQC band-pack companion script (showcase of the Lua scripting layer).
-- Flags data-shape anomalies the compiled Java checks do not cover.
-- Scripts are read-only by construction: they see qc.* metrics and report().

local tracks = qc.tracks()
local totalNotes = 0
local totalMeasures = 0
for i = 1, #tracks do
	totalNotes = totalNotes + tracks[i].noteCount
	if tracks[i].measures > totalMeasures then
		totalMeasures = tracks[i].measures
	end
end

if totalMeasures > 0 then
	local density = totalNotes / totalMeasures
	if density > 40 then
		report("info", "band.script_note_density",
			string.format("very dense writing: %.1f notes per measure across %d tracks", density, #tracks))
	end
end

if totalMeasures > 0 and totalMeasures < 8 then
	report("warn", "band.script_too_short",
		"song has fewer than 8 measures - any quality verdict is unreliable")
end