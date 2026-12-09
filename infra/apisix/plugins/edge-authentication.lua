
local core = require("apisix.core")
local jwt = require("resty.jwt")
local openidc = require("resty.openidc")

local plugin_name = "edge-authentication"

-- Plugin Configuration Schema
local schema = {
    type = "object",
    additionalProperties = false,

    properties = {
        audience = {
            type = "string",
            minLength = 1
        },

        issuers = {
            type = "object",
            minProperties = 1,

            additionalProperties = {
                type = "object",
                additionalProperties = false,

                properties = {
                    jwks_uri = {
                        type = "string",
                        minLength = 1
                    },

                    allowed_clients = {
                        type = "array",
                        minItems = 1,
                        uniqueItems = true,

                        items = {
                            type = "string",
                            minLength = 1
                        }
                    }
                },

                required = {
                    "jwks_uri",
                    "allowed_clients"
                }
            }
        },

        public_routes = {
            type = "array",
            default = {},

            items = {
                type = "object",
                additionalProperties = false,

                properties = {
                    method = {
                        type = "string",
                        enum = {
                            "GET",
                            "POST",
                            "PUT",
                            "PATCH",
                            "DELETE",
                            "HEAD",
                            "OPTIONS"
                        }
                    },

                    pattern = {
                        type = "string",
                        minLength = 1
                    }
                },

                required = {
                    "method",
                    "pattern"
                }
            }
        },

        max_token_lifetime_seconds = {
            type = "integer",
            minimum = 1,
            maximum = 300,
            default = 300
        },

        clock_skew_seconds = {
            type = "integer",
            minimum = 0,
            maximum = 60,
            default = 30
        },

        max_authorization_header_bytes = {
            type = "integer",
            minimum = 1024,
            maximum = 32768,
            default = 16384
        },

        jwks_timeout_ms = {
            type = "integer",
            minimum = 100,
            maximum = 10000,
            default = 3000
        },

        jwks_cache_seconds = {
            type = "integer",
            minimum = 1,
            maximum = 3600,
            default = 300
        },

        allow_insecure_jwks = {
            type = "boolean",
            default = false
        }
    },

    required = {
        "audience",
        "issuers"
    }
}

-- Plugin Metadata
local _M = {
    version = 0.1,
    priority = 2500,
    name = plugin_name,
    schema = schema
}

-- Configuration Validation
function _M.check_schema(conf)
    local ok, err = core.schema.check(schema, conf)

    if not ok then
        return false, err
    end

    -- Require HTTPS JWKS endpoints unless explicitly permitted
    -- for local development.
    for issuer, trusted in pairs(conf.issuers) do
        if not issuer:match("^https?://") then
            return false, "Invalid issuer URL"
        end

        local jwks_uri = trusted.jwks_uri

        if not jwks_uri:match("^https://") then
            if not conf.allow_insecure_jwks or
               not jwks_uri:match("^http://") then
                return false, "JWKS endpoint must use HTTPS"
            end
        end
    end

    -- Validate public route patterns before accepting policy.
    for _, route in ipairs(conf.public_routes or {}) do
        local pattern = route.pattern

        if pattern:sub(1, 1) ~= "^" or
           pattern:sub(-1) ~= "$" then
            return false, "Public route patterns must be anchored"
        end

        local _, _, regex_err = ngx.re.find(
            "",
            pattern,
            "j"
        )

        if regex_err then
            return false, "Invalid public route pattern"
        end
    end

    return true
end

-- Authentication Failure
local function deny()
    ngx.header["WWW-Authenticate"] =
        'Bearer error="invalid_token"'

    return 401, {
        message = "Unauthorized"
    }
end

-- Common Claim Validation
local function is_non_empty_string(value)
    return type(value) == "string" and
           value:find("%S") ~= nil
end

local function is_integer(value)
    return type(value) == "number" and
           value == value and
           value ~= math.huge and
           value ~= -math.huge and
           value % 1 == 0
end

-- Public Route Evaluation
local function is_public_route(conf, ctx)
    local method = ngx.req.get_method()
    local path = ngx.var.uri

    if type(path) ~= "string" then
        return false
    end

    for _, route in ipairs(conf.public_routes or {}) do
        if method == route.method then
            local from, _, err = ngx.re.find(
                path,
                route.pattern,
                "jo"
            )

            if err then
                core.log.error(
                    plugin_name,
                    ": public route evaluation failed"
                )

                return false
            end

            if from then
                return true
            end
        end
    end

    return false
end

-- Bearer Token Extraction
local function extract_bearer_token(conf, ctx)
    -- Inspect all request headers to reject duplicate
    -- Authorization headers.
    local headers, err = ngx.req.get_headers(0)

    if err then
        return nil
    end

    local header = headers["authorization"]

    if type(header) ~= "string" then
        return nil
    end

    local max_bytes =
        conf.max_authorization_header_bytes or 16384

    if #header > max_bytes then
        return nil
    end

    local scheme, token = header:match(
        "^(%S+)%s+(%S+)$"
    )

    if not scheme or
       scheme:lower() ~= "bearer" or
       not token then
        return nil
    end

    -- Require a compact signed JWT with three non-empty
    -- base64url segments.
    if not token:match(
        "^[A-Za-z0-9_-]+%.[A-Za-z0-9_-]+%.[A-Za-z0-9_-]+$"
    ) then
        return nil
    end

    return token
end

-- Unverified JWT Parsing
local function parse_unverified_token(token)
    local ok, parsed = pcall(
        jwt.load_jwt,
        jwt,
        token
    )

    if not ok or
       type(parsed) ~= "table" or
       not parsed.valid or
       type(parsed.header) ~= "table" or
       type(parsed.payload) ~= "table" then
        return nil
    end

    -- Prevent algorithm confusion.
    if parsed.header.alg ~= "RS256" then
        return nil
    end

    -- Require a Keycloak signing key identifier.
    if not is_non_empty_string(parsed.header.kid) then
        return nil
    end

    -- Unsupported critical JOSE extensions.
    if parsed.header.crit ~= nil then
        return nil
    end

    return parsed
end

-- Trusted Issuer Resolution
local function resolve_trusted_issuer(conf, parsed)
    local issuer = parsed.payload.iss

    if not is_non_empty_string(issuer) then
        return nil, nil
    end

    -- The unverified issuer is used ONLY as an allowlist key.
    -- Never construct a network URL from unverified claims.
    local trusted = conf.issuers[issuer]

    if type(trusted) ~= "table" then
        return nil, nil
    end

    return issuer, trusted
end

-- Cryptographic JWT Verification
local function verify_signature(
    conf,
    token,
    issuer,
    trusted
)
    local opts = {
        discovery = {
            issuer = issuer,
            jwks_uri = trusted.jwks_uri
        },

        ssl_verify = "yes",

        token_signing_alg_values_expected = {
            "RS256"
        },

        accept_none_alg = false,
        accept_unsupported_alg = false,

        iat_slack = 0,

        timeout = conf.jwks_timeout_ms or 3000,

        cache_segment = plugin_name .. ":" .. issuer,

        jwt_verification_cache_ignore = true,

        jwk_expires_in = conf.jwks_cache_seconds or 300
    }

    local ok, claims, err = pcall(
        openidc.jwt_verify,
        token,
        opts
    )

    if not ok or
       err or
       type(claims) ~= "table" then
        return nil
    end

    return claims
end

-- Issuer Validation
local function validate_issuer(claims, issuer)
    return claims.iss == issuer
end

-- Audience Validation
local function validate_audience(claims, audience)
    local aud = claims.aud

    if type(aud) == "string" then
        return aud == audience
    end

    if type(aud) ~= "table" then
        return false
    end

    -- Require exactly one audience.
    -- Reject tokens also addressed to internal services.
    if #aud ~= 1 or aud[1] ~= audience then
        return false
    end

    for key, _ in pairs(aud) do
        if key ~= 1 then
            return false
        end
    end

    return true
end

-- Temporal Claim Validation
local function validate_temporal_claims(conf, claims)
    local now = ngx.time()

    local skew =
        conf.clock_skew_seconds or 30

    local max_lifetime =
        conf.max_token_lifetime_seconds or 300

    local exp = claims.exp
    local iat = claims.iat
    local nbf = claims.nbf

    -- Expiration is mandatory and strictly enforced.
    if not is_integer(exp) or exp <= now then
        return false
    end

    -- Issued-at is mandatory.
    if not is_integer(iat) or iat < 0 then
        return false
    end

    -- Allow limited clock skew for issued-at.
    if iat > now + skew then
        return false
    end

    if exp <= iat then
        return false
    end

    -- Enforce maximum external token lifetime.
    if exp - iat > max_lifetime then
        return false
    end

    -- Not-before is optional but strictly enforced
    -- when present.
    if nbf ~= nil then
        if not is_integer(nbf) or
           nbf < 0 or
           nbf > now or
           nbf >= exp then
            return false
        end
    end

    return true
end

-- Credential Classification
local function validate_credential_type(claims)
    return claims.credential_type == "EXTERNAL_USER" and
           claims.typ == "Bearer"
end

-- Authorized Client Validation
local function validate_authorized_client(claims, trusted)
    if not is_non_empty_string(claims.azp) then
        return false
    end

    for _, client in ipairs(trusted.allowed_clients) do
        if claims.azp == client then
            return true
        end
    end

    return false
end

-- Identity and Session Claim Validation
local function validate_identity_claims(claims)
    local required_claims = {
        "sub",
        "jti",
        "sid"
    }

    for _, name in ipairs(required_claims) do
        if not is_non_empty_string(claims[name]) then
            return false
        end
    end

    return true
end

-- Trusted Request Authentication Context
local function set_authentication_context(ctx, claims, token)
    -- Internal request-local state.
    -- Never expose this context through client-facing headers
    -- or include its contents in logs.
    ctx.carzoneauto_auth = {
        authenticated = true,
        credential_type = claims.credential_type,

        issuer = claims.iss,
        subject = claims.sub,
        audience = claims.aud,
        authorized_party = claims.azp,

        token_id = claims.jti,
        session_id = claims.sid,

        issued_at = claims.iat,
        expires_at = claims.exp,

        external_token = token
    }
end

-- APISIX Access Phase
function _M.access(conf, ctx)
    -- Never reuse authentication state.
    ctx.carzoneauto_auth = nil

    -- Step 1: Explicit public route exemption.
    if is_public_route(conf, ctx) then
        ctx.carzoneauto_auth = {
            authenticated = false,
            public_route = true
        }

        return
    end

    -- Step 2: Extract the external bearer token.
    local token = extract_bearer_token(conf, ctx)

    if not token then
        return deny()
    end

    -- Step 3: Parse unverified JWT metadata.
    local parsed = parse_unverified_token(token)

    if not parsed then
        return deny()
    end

    -- Step 4: Resolve the trusted issuer configuration.
    local issuer, trusted = resolve_trusted_issuer(
        conf,
        parsed
    )

    if not issuer or not trusted then
        return deny()
    end

    -- Step 5: Verify the cryptographic signature.
    local claims = verify_signature(
        conf,
        token,
        issuer,
        trusted
    )

    if not claims then
        return deny()
    end

    -- All claims below have passed signature verification.

    -- Step 6: Validate issuer.
    if not validate_issuer(claims, issuer) then
        return deny()
    end

    -- Step 7: Validate the exact gateway audience.
    if not validate_audience(claims, conf.audience) then
        return deny()
    end

    -- Step 8: Validate token timestamps and lifetime.
    if not validate_temporal_claims(conf, claims) then
        return deny()
    end

    -- Step 9: Validate credential classification.
    if not validate_credential_type(claims) then
        return deny()
    end

    -- Step 10: Validate the authorized client.
    if not validate_authorized_client(claims, trusted) then
        return deny()
    end

    -- Step 11: Validate identity and session claims.
    if not validate_identity_claims(claims) then
        return deny()
    end

    -- Step 12: Establish trusted request-local context.
    set_authentication_context(ctx, claims, token)

    -- Successful authentication.
    -- Continue to subsequent APISIX plugins.
end

return _M