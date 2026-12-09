
local core = require("apisix.core")
local random = require("resty.random")
local resty_string = require("resty.string")

local plugin_name = "edge-header-sanitization"

local reserved_headers = {
    ["x-user-id"] = true,
    ["x-customer-id"] = true,
    ["x-employee-id"] = true,
    ["x-store-id"] = true,
    ["x-account-type"] = true
}

local protected_headers = {
    ["authorization"] = true,
    ["host"] = true,
    ["content-length"] = true,
    ["transfer-encoding"] = true,
    ["connection"] = true,
    ["x-correlation-id"] = true
}

local schema = {
    type = "object",
    additionalProperties = false,
    properties = {
        additional_reserved_headers = {
            type = "array",
            uniqueItems = true,
            maxItems = 128,
            items = {
                type = "string",
                minLength = 1,
                maxLength = 128,
                pattern = "^[A-Za-z0-9-]+$"
            },
            default = {}
        },
        max_correlation_id_length = {
            type = "integer",
            minimum = 32,
            maximum = 128,
            default = 128
        }
    }
}

local _M = {
    version = 0.1,
    priority = 2600,
    name = plugin_name,
    schema = schema
}

local function normalize_header_name(name)
    return string.lower(name)
end

function _M.check_schema(conf)
    local ok, err = core.schema.check(schema, conf)

    if not ok then
        return false, err
    end

    local seen = {}

    for _, name in ipairs(
        conf.additional_reserved_headers or {}
    ) do
        local normalized = normalize_header_name(name)

        if protected_headers[normalized] then
            return false,
                "Cannot strip protected header: " .. name
        end

        if seen[normalized] then
            return false,
                "Duplicate reserved header: " .. name
        end

        seen[normalized] = true
    end

    return true
end

local function build_reserved_headers(conf)
    local headers = {}

    for name in pairs(reserved_headers) do
        headers[name] = true
    end

    for _, name in ipairs(
        conf.additional_reserved_headers or {}
    ) do
        headers[normalize_header_name(name)] = true
    end

    return headers
end

local function strip_reserved_headers(conf, ctx)
    local headers = build_reserved_headers(conf)

    for name in pairs(headers) do
        core.request.set_header(ctx, name, nil)
    end
end

local function is_valid_correlation_id(value, max_length)
    if type(value) ~= "string" then
        return false
    end

    if #value == 0 or #value > max_length then
        return false
    end

    return ngx.re.find(
        value,
        [[\A[A-Za-z0-9][A-Za-z0-9._-]*\z]],
        "jo"
    ) ~= nil
end

local function generate_correlation_id()
    local bytes, err = random.bytes(16, true)

    if not bytes then
        return nil, err
    end

    return resty_string.to_hex(bytes)
end

local function sanitize_correlation_id(conf, ctx)
    local headers = ngx.req.get_headers(0)
    local correlation_id = headers["x-correlation-id"]

    local max_length =
        conf.max_correlation_id_length or 128

    if not is_valid_correlation_id(
        correlation_id,
        max_length
    ) then
        local generated, err = generate_correlation_id()

        if not generated then
            core.log.error(
                "Failed to generate correlation ID"
            )

            return false, err
        end

        correlation_id = generated
    end

    core.request.set_header(
        ctx,
        "X-Correlation-ID",
        correlation_id
    )

    ctx.carzoneauto_correlation_id = correlation_id

    return true
end

function _M.access(conf, ctx)
    strip_reserved_headers(conf, ctx)

    local ok = sanitize_correlation_id(conf, ctx)

    if not ok then
        return 500, {
            message = "Internal Server Error"
        }
    end
end

return _M